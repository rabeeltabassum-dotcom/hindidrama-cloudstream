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
    override var name = "NetOut v11"
    override val loadLinksTimeoutMs = 35_000L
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

        // Stage 2: observe the real browser request graph. Using app.get(..., interceptor)
        // only returns the first intercepted request; resolveUsingWebView exposes all matching
        // iframe/API/manifest requests while the page continues running.
        val playerHosts = Regex("""(?i)(vidout\.pages\.dev|embed\.vidrift\.net)""")
        val streamRequests = Regex("""(?i)(\.m3u8(?:$|[?#])|\.mpd(?:$|[?#])|master\.txt|playlist|manifest)""")
        val observed = linkedMapOf<String, okhttp3.Request>()

        // The website may show a profile chooser / browser-continuation overlay before
        // constructing its player. Click only explicit continuation controls and a
        // visible profile tile when the chooser is present.
        val interactionScript = """
            (function() {
              if (window.__netoutAutoContinue) return 'already-running';
              window.__netoutAutoContinue = true;
              const visible = e => !!(e && (e.offsetWidth || e.offsetHeight || e.getClientRects().length));
              const norm = e => (e.innerText || e.getAttribute('aria-label') || '').trim().toLowerCase();
              let attempts = 0;
              const timer = setInterval(() => {
                attempts++;
                const els = Array.from(document.querySelectorAll('button,[role="button"],a,[tabindex],img')).filter(visible);
                const cont = els.find(e => /continue in (web )?browser|web browser/.test(norm(e)));
                if (cont) { cont.click(); clearInterval(timer); return; }
                const heading = (document.body && document.body.innerText || '').toLowerCase();
                if (/who.?s watching|choose.*profile|select.*profile/.test(heading)) {
                  const explicit = document.querySelector('a[href*="profile"],[data-profile],.profile-card,.profile');
                  let tile = explicit && visible(explicit) ? explicit : null;
                  if (!tile) {
                    const labels = Array.from(document.querySelectorAll('*')).filter(e =>
                      visible(e) && e.children.length < 3 && /^person\\s*[123]$/i.test((e.innerText || '').trim())
                    );
                    if (labels.length) {
                      tile = labels[0];
                      for (let n = 0; n < 3 && tile.parentElement; n++) {
                        if (tile.matches('button,a,[role="button"]')) break;
                        tile = tile.parentElement;
                      }
                    }
                  }
                  if (!tile) {
                    tile = els.find(e => e.tagName === 'IMG' && /profile|person/i.test((e.alt || '') + ' ' + (e.src || '')));
                    if (tile) tile = tile.closest('button,a,[role="button"]') || tile.parentElement || tile;
                  }
                  if (tile && visible(tile)) { tile.click(); return; }
                }
                if (attempts >= 45) clearInterval(timer);
              }, 700);
              return 'auto-continue-installed';
            })();
        """.trimIndent()

        try {
            val observer = WebViewResolver(
                interceptUrl = Regex("""(?!)"""),
                additionalUrls = listOf(
                    playerHosts,
                    streamRequests,
                    Regex("""(?i)/api/[^?#]+"""),
                    Regex("""(?i)/urlset/[^?#]+"""),
                    Regex("""(?i)https?://[^/]+\\.cfd/[^?#]+""")
                ),
                useOkhttp = false,
                script = interactionScript,
                timeout = 32_000L
            )
            observer.resolveUsingWebView(
                data,
                referer = mainUrl,
                method = "GET",
                requestCallBack = { request ->
                    val requestUrl = request.url.toString()
                    if (playerHosts.containsMatchIn(requestUrl) ||
                        streamRequests.containsMatchIn(requestUrl) ||
                        Regex("""(?i)/api/[^?#]+|/urlset/[^?#]+|https?://[^/]+\\.cfd/[^?#]+""").containsMatchIn(requestUrl)
                    ) {
                        observed.putIfAbsent(requestUrl, request)
                    }
                    false
                }
            )
        } catch (_: Exception) {
            // Continue with any requests captured before a WebView/network failure.
        }

        // Stage 3: pass the exact dynamically requested iframe page to registered extractors.
        val playerPages = observed.keys.filter { playerHosts.containsMatchIn(it) }
            .filterNot { streamRequests.containsMatchIn(it) }
            .distinct()
        for (playerPage in playerPages) {
            try {
                if (loadExtractor(playerPage, data, subtitleCallback, callback)) return true
            } catch (_: Exception) {
                // Try captured manifest requests.
            }
        }

        // Stage 4: resolve actual manifests with the browser's captured request headers.
        for ((manifestUrl, request) in observed) {
            if (!streamRequests.containsMatchIn(manifestUrl)) continue
            val referer = request.header("Referer") ?: playerPages.firstOrNull() ?: data
            val headers = request.headers.toMultimap().mapValues { it.value.joinToString(",") }.toMutableMap()
            headers["Origin"] = request.header("Origin") ?: "https://vidout.pages.dev"
            headers["Referer"] = referer
            headers["User-Agent"] = request.header("User-Agent") ?: USER_AGENT
            try {
                val links = M3u8Helper.generateM3u8(name, manifestUrl, referer, headers = headers)
                links.forEach(callback)
                if (links.isNotEmpty()) return true
            } catch (_: Exception) {
                // Try the next captured manifest.
            }
        }

        return false
    }
}
