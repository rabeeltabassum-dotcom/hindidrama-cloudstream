package com.example.netout

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.json.JSONObject
import java.net.URLEncoder

class NetOutProvider : MainAPI() {
    override var mainUrl = "https://netout.pages.dev"
    override var name = "NetOut v4"
    override var lang = "en"
    override val hasMainPage = true
    override val usesWebView = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val tmdbBase = "https://api.themoviedb.org/3"
    // TMDB v3 application key supplied by the plugin owner.
    private val tmdbKey = "04d2db29b09b65ecaf995757cd0b8f49"
    private val imageBase = "https://image.tmdb.org/t/p/w500"
    private val embedBase = "https://embed.vidrift.net/embed"

    private fun apiUrl(path: String): String {
        val separator = if (path.contains("?")) "&" else "?"
        return tmdbBase + path + separator + "api_key=" + tmdbKey
    }

    private suspend fun json(path: String): JSONObject? = try {
        val response = app.get(apiUrl(path), timeout = 20_000)
        if (response.isSuccessful) JSONObject(response.text) else null
    } catch (_: Exception) {
        null
    }

    private fun poster(value: String?): String? =
        value?.takeIf { it.startsWith("/") }?.let { imageBase + it }

    private fun title(item: JSONObject, type: String): String =
        item.optString(if (type == "tv") "name" else "title")
            .ifBlank { item.optString("original_name").ifBlank { item.optString("original_title") } }

    private fun tmdbItem(item: JSONObject, type: String): SearchResponse? {
        val id = item.optInt("id", 0)
        val name = title(item, type).trim()
        if (id <= 0 || name.isBlank()) return null
        val route = mainUrl + "/__cloudstream/" + type + "/" + id
        val result = if (type == "tv") {
            newTvSeriesSearchResponse(name, route, TvType.TvSeries)
        } else {
            newMovieSearchResponse(name, route, TvType.Movie)
        }
        result.posterUrl = poster(item.optString("poster_path").takeIf { it != "null" })
        return result
    }

    private data class Shelf(val title: String, val path: String, val mediaType: String)

    private val shelves = listOf(
        Shelf("Trending", "/trending/all/week", "all"),
        Shelf("Popular Movies", "/movie/popular", "movie"),
        Shelf("Popular Series", "/tv/popular", "tv"),
        Shelf("Animation Movies", "/discover/movie?with_genres=16&sort_by=popularity.desc", "movie"),
        Shelf("Animation Series", "/discover/tv?with_genres=16&sort_by=popularity.desc", "tv")
    )

    override val mainPage = mainPageOf(*shelves.map { it.path to it.title }.toTypedArray())

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val shelf = shelves.firstOrNull { it.path == request.data } ?: shelves.first()
        val separator = if (shelf.path.contains("?")) "&" else "?"
        val payload = json(shelf.path + separator + "page=" + page)
        val items = payload?.optJSONArray("results")
        val results = ArrayList<SearchResponse>()
        if (items != null) {
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val type = if (shelf.mediaType == "all") item.optString("media_type") else shelf.mediaType
                if (type != "movie" && type != "tv") continue
                tmdbItem(item, type)?.let(results::add)
            }
        }
        return newHomePageResponse(
            listOf(HomePageList(shelf.title, results)),
            hasNext = items != null && items.length() > 0
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val payload = json("/search/multi?query=" + encoded + "&include_adult=false&page=1")
        val items = payload?.optJSONArray("results") ?: return emptyList()
        val results = linkedMapOf<String, SearchResponse>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val type = item.optString("media_type")
            if (type != "movie" && type != "tv") continue
            val result = tmdbItem(item, type) ?: continue
            results[result.url] = result
        }
        return results.values.toList()
    }

    private data class Route(val type: String, val id: Int)

    private fun parseRoute(value: String): Route? {
        val match = Regex("""/__cloudstream/(movie|tv)/(\d+)""").find(value) ?: return null
        return Route(match.groupValues[1], match.groupValues[2].toIntOrNull() ?: return null)
    }

    override suspend fun load(url: String): LoadResponse {
        val route = parseRoute(url) ?: throw ErrorLoadingException("Invalid NetOut title URL")
        val endpoint = if (route.type == "tv") "/tv/" + route.id else "/movie/" + route.id
        val details = json(endpoint) ?: throw ErrorLoadingException("TMDB title details could not be loaded")
        val name = title(details, route.type).ifBlank { "NetOut" }
        val overview = details.optString("overview").takeIf { it.isNotBlank() }
        val posterUrl = poster(details.optString("poster_path").takeIf { it != "null" })
        val backdrop = poster(details.optString("backdrop_path").takeIf { it != "null" })

        if (route.type == "movie") {
            val playerUrl = embedBase + "/movie/" + route.id
            return newMovieLoadResponse(name, url, TvType.Movie, playerUrl) {
                this.posterUrl = posterUrl
                this.backgroundPosterUrl = backdrop
                this.plot = overview
            }
        }

        val episodes = ArrayList<Episode>()
        val seasons = details.optJSONArray("seasons")
        if (seasons != null) {
            for (s in 0 until seasons.length()) {
                val seasonObj = seasons.optJSONObject(s) ?: continue
                val seasonNumber = seasonObj.optInt("season_number", 0)
                if (seasonNumber <= 0) continue
                val seasonDetails = json("/tv/" + route.id + "/season/" + seasonNumber) ?: continue
                val eps = seasonDetails.optJSONArray("episodes") ?: continue
                for (e in 0 until eps.length()) {
                    val ep = eps.optJSONObject(e) ?: continue
                    val episodeNumber = ep.optInt("episode_number", 0)
                    if (episodeNumber <= 0) continue
                    val episodeName = ep.optString("name").ifBlank { "Episode " + episodeNumber }
                    val still = poster(ep.optString("still_path").takeIf { it != "null" })
                    val playerUrl = embedBase + "/tv/" + route.id + "/" + seasonNumber + "/" + episodeNumber
                    episodes.add(newEpisode(playerUrl) {
                        this.name = "S" + seasonNumber + " E" + episodeNumber + " - " + episodeName
                        this.season = seasonNumber
                        this.episode = episodeNumber
                        this.posterUrl = still
                        this.description = ep.optString("overview").takeIf { it.isNotBlank() }
                    })
                }
            }
        }
        if (episodes.isEmpty()) {
            val playerUrl = embedBase + "/tv/" + route.id + "/1/1"
            episodes.add(newEpisode(playerUrl) { this.name = "Episode 1"; this.season = 1; this.episode = 1 })
        }
        return newTvSeriesLoadResponse(name, url, TvType.TvSeries, episodes) {
            this.posterUrl = posterUrl
            this.backgroundPosterUrl = backdrop
            this.plot = overview
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // VidRift specifies iframe embedding; its embed URL is not a direct media file.
        return try {
            loadExtractor(data, mainUrl, subtitleCallback, callback)
        } catch (_: Exception) {
            false
        }
    }
}
