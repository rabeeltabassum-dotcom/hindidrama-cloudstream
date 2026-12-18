package com.example.netout

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.M3u8Helper
import org.json.JSONObject
import java.net.URLEncoder

class NetOutProvider : MainAPI() {
    override var mainUrl = "https://netout.pages.dev"
    override var name = "NetOut v8"
    override val loadLinksTimeoutMs = 90_000L
    override var lang = "en"
    override val hasMainPage = true
    override val usesWebView = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val tmdbBase = "https://api.themoviedb.org/3"
    // TMDB is used only for catalogue metadata and artwork.
    private val tmdbKey = "04d2db29b09b65ecaf995757cd0b8f49"
    private val imageBase = "https://image.tmdb.org/t/p/w500"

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
            // Use NetOut's own watch route. Do not fabricate a VidRift URL from a TMDB ID.
            val watchUrl = mainUrl + "/watch/movie/" + route.id
            return newMovieLoadResponse(name, url, TvType.Movie, watchUrl) {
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
                    // Match the site's watch URL pattern for a specific episode.
                    val watchUrl = mainUrl + "/watch/tv/" + route.id + "/" + seasonNumber + "/" + episodeNumber
                    episodes.add(newEpisode(watchUrl) {
                        this.name = "S" + seasonNumber + " E" + episodeNumber + " - " + episodeName
                        this.season = seasonNumber
                        this.episode = episodeNumber
                        this.posterUrl = still
                        this.description = ep.optString("overview").takeIf { it.isNotBlank() }
                    })
                }
            }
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
        // NetOut v8: discover the dynamic VidOut iframe before resolving its stream.\n        // NetOut inserts the VidOut player iframe with JavaScript. First let
        // WebView discover that iframe URL; the static HTML often has no src.
        val playerHosts = Regex("""(?i)(vidout\.pages\.dev|embed\.vidrift\.net)""")
        val manifestPattern = Regex("""(?i)(m3u8|master\.txt|playlist|manifest)""")

        suspend fun emitM3u8(url: String, referer: String): Boolean {
            return try {
                val headers = mapOf(
                    "Origin" to "https://vidout.pages.dev",
                    "Referer" to referer,
                    "User-Agent" to USER_AGENT,
                    "Accept" to "*/*"
                )
                val links = M3u8Helper.generateM3u8(
                    name,
                    url,
                    referer,
                    headers = headers
                )
                links.forEach(callback)
                links.isNotEmpty()
            } catch (_: Exception) {
                false
            }
        }

        // Stage 1: static iframe extraction, when the page exposes it.
        val staticCandidates = linkedSetOf<String>()
        try {
            val doc = app.get(data, timeout = 20_000).document
            doc.select("iframe").forEach { frame ->
                val src = frame.absUrl("src").ifBlank {
                    frame.attr("data-src").ifBlank { frame.attr("src") }
                }
                if (src.startsWith("http://") || src.startsWith("https://")) {
                    staticCandidates.add(src)
                }
            }
            doc.select("[data-src], [data-embed], [data-url]").forEach { element ->
                listOf("data-src", "data-embed", "data-url").forEach { key ->
                    val value = element.attr(key).trim()
                    if (value.startsWith("http://") || value.startsWith("https://")) {
                        staticCandidates.add(value)
                    }
                }
            }
        } catch (_: Exception) {
            // Continue with WebView; this page relies on client-side rendering.
        }

        for (candidate in staticCandidates) {
            try {
                if (loadExtractor(candidate, data, subtitleCallback, callback)) return true
            } catch (_: Exception) {
                // Try the next candidate.
            }
        }

        // Stage 2: execute NetOut in Android WebView and capture the dynamically
        // inserted VidOut/Vidrift iframe request. This is deliberately separate
        // from manifest interception: the iframe URL is not itself a media URL.
        var playerUrl: String? = null
        try {
            val iframeResolver = WebViewResolver(
                interceptUrl = playerHosts,
                additionalUrls = listOf(playerHosts),
                useOkhttp = false,
                timeout = 30_000L
            )
            val response = app.get(
                data,
                referer = mainUrl,
                interceptor = iframeResolver
            )
            playerUrl = response.url.takeIf {
                it.isNotBlank() && it != data && playerHosts.containsMatchIn(it)
            }
        } catch (_: Exception) {
            // Some site versions navigate directly to the player.
        }

        val playerPages = linkedSetOf<String>()
        playerUrl?.let(playerPages::add)
        playerPages.add(data)

        // Stage 3: give CloudStream extractors the actual player page, not just
        // the NetOut catalogue/watch wrapper.
        for (playerPage in playerPages) {
            try {
                if (loadExtractor(playerPage, data, subtitleCallback, callback)) return true
            } catch (_: Exception) {
                // Try manifest interception below.
            }

            // Stage 4: intercept a real manifest from the player WebView.
            try {
                val manifestResolver = WebViewResolver(
                    interceptUrl = manifestPattern,
                    additionalUrls = listOf(manifestPattern),
                    useOkhttp = false,
                    timeout = 45_000L
                )
                val response = app.get(
                    playerPage,
                    referer = data,
                    interceptor = manifestResolver
                )
                val manifestUrl = response.url
                if (manifestUrl.isNotBlank() && manifestPattern.containsMatchIn(manifestUrl)) {
                    if (emitM3u8(manifestUrl, playerPage)) return true
                }
            } catch (_: Exception) {
                // Continue to the next possible player page.
            }
        }

        return false
    }
}
