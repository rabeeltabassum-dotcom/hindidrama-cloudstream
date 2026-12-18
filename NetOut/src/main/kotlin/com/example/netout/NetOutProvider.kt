package com.example.netout

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Element
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONTokener
import org.jsoup.Jsoup

/**
 * NetOut public catalogue integration.
 *
 * The provider reads publicly visible catalogue pages and delegates playback to
 * NetOut's own player or registered CloudStream extractors. It does not bypass
 * sign-in, access controls, DRM, or other restrictions imposed by the site.
 */
class NetOutProvider : MainAPI() {
    override var mainUrl = "https://netout.pages.dev"
    override var name = "NetOut v2"
    override var lang = "en"
    override val hasMainPage = true
    override val usesWebView = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private data class Section(val title: String, val url: String, val type: TvType)

    private val sections = listOf(
        Section("Home", "$mainUrl/home", TvType.Movie),
        Section("Movies", "$mainUrl/Movies", TvType.Movie),
        Section("Shows", "$mainUrl/TV", TvType.TvSeries),
        Section("Anime & Animation", "$mainUrl/Anime", TvType.TvSeries),
        Section("New & Popular", "$mainUrl/latest", TvType.Movie),
        Section("Browse All", "$mainUrl/browse", TvType.Movie)
    )

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(*sections.map { it.url to it.title }.toTypedArray())

    private fun absoluteUrl(raw: String, base: String): String? {
        val value = raw.trim()
        if (value.isBlank() || value.startsWith("javascript:", true) ||
            value.startsWith("data:", true) || value.startsWith("#")) return null
        return try {
            URI(base).resolve(value).toString().substringBefore('#').takeIf {
                it.startsWith("$mainUrl/") || it == mainUrl
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun inferType(url: String, fallback: TvType): TvType {
        val path = try { URI(url).path.orEmpty().lowercase() } catch (_: Exception) { url.lowercase() }
        return when {
            path.contains("movie") || path.contains("film") -> TvType.Movie
            path.contains("anime") || path.contains("tv") || path.contains("show") ||
                path.contains("series") || path.contains("drama") || path.contains("episode") ->
                TvType.TvSeries
            else -> fallback
        }
    }

    private fun Element.toCatalogItem(pageUrl: String, fallback: TvType): SearchResponse? {
        val href = absoluteUrl(attr("href"), pageUrl) ?: return null
        val cleanPath = try { URI(href).path.orEmpty().lowercase() } catch (_: Exception) { "" }
        if (href.trimEnd('/') == pageUrl.trimEnd('/') ||
            cleanPath in listOf("", "/home", "/movies", "/tv", "/anime", "/browse", "/latest", "/search")) return null
        if (cleanPath.startsWith("/help") || cleanPath.startsWith("/privacy") ||
            cleanPath.startsWith("/terms") || cleanPath.startsWith("/account") ||
            cleanPath.startsWith("/profile") || cleanPath.startsWith("/my-list")) return null

        // NetOut renders some catalogue card titles beside, rather than inside,
        // the clickable image link. Inspect nearby card wrappers as fallbacks.
        val cardNodes = listOfNotNull(this, parent(), parent()?.parent(), parent()?.parent()?.parent())
        val image = cardNodes.asSequence().mapNotNull { it.selectFirst("img") }.firstOrNull()
        val heading = cardNodes.asSequence()
            .mapNotNull { it.selectFirst("h1,h2,h3,h4,h5,[class*=title],[class*=name]") }
            .firstOrNull()
        val title = sequenceOf(
            attr("title"),
            attr("aria-label"),
            heading?.text().orEmpty(),
            image?.attr("alt").orEmpty(),
            cardNodes.asSequence().map { it.text() }.firstOrNull { it.length in 2..160 }.orEmpty()
        ).map { it.trim().replace(Regex("\\s+"), " ") }
            .firstOrNull { it.length in 2..160 } ?: return null

        if (title.equals("play info", true) || title.equals("my list", true) ||
            title.equals("see all", true) || title.equals("home", true) ||
            title.equals("movies", true) || title.equals("shows", true)) return null

        val type = inferType(href, fallback)
        val item = if (type == TvType.TvSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries)
        } else {
            newMovieSearchResponse(title, href, TvType.Movie)
        }
        item.posterUrl = image?.let {
            sequenceOf(it.attr("data-src"), it.attr("data-lazy-src"),
                it.attr("data-original"), it.attr("src"))
                .mapNotNull { raw -> absoluteUrl(raw, pageUrl) ?: raw.takeIf { it.startsWith("https://") } }
                .firstOrNull()
        }
        return item
    }

    private fun extractCatalog(doc: org.jsoup.nodes.Document, pageUrl: String, fallback: TvType): List<SearchResponse> {
        val found = linkedMapOf<String, SearchResponse>()
        doc.select("a[href]").forEach { anchor ->
            val item = anchor.toCatalogItem(pageUrl, fallback) ?: return@forEach
            found[item.url.substringBefore('?').trimEnd('/')] = item
        }
        return found.values.toList()
    }

    private suspend fun fetchPage(url: String): org.jsoup.nodes.Document? = try {
        val response = app.get(url, headers = headers)
        if (response.isSuccessful) response.document else null
    } catch (_: Exception) {
        null
    }

    /**
     * NetOut fills catalogue shelves with JavaScript after the initial HTML arrives.
     * A normal OkHttp response therefore contains the shell but no card links.
     * Render the public page in CloudStream's WebView and snapshot its live DOM.
     */
    private suspend fun fetchRenderedPage(url: String): org.jsoup.nodes.Document? {
        val renderedHtml = AtomicReference<String?>(null)
        return try {
            val resolver = WebViewResolver(
                interceptUrl = Regex("""https?://image\.tmdb\.org/t/p/.*"""),
                additionalUrls = listOf(Regex("""https?://netout\.pages\.dev/.*"""), Regex("""https?://.*""")),
                userAgent = null,
                useOkhttp = false,
                // NetOut exposes a browser continuation action in its public page shell.
                // Activate that action when present, then snapshot the resulting DOM.
                // The script is re-run as WebView resources load, so later snapshots
                // can include shelves populated after the initial document response.
                script = """(function() {
                    try {
                        var norm = function(v) { return (v || '').replace(/[’‘]/g, "'").replace(/\s+/g, ' ').trim().toLowerCase(); };
                        var visible = function(el) { return !!(el && el.getClientRects && el.getClientRects().length); };
                        var textOf = function(el) { return norm(el && (el.innerText || el.textContent)); };

                        // The site first displays a "Who's watching?" profile chooser.
                        // Pick the first standard profile (Person 1) if no profile is active.
                        var bodyText = textOf(document.body);
                        if (/who's watching/.test(bodyText)) {
                            var profile = Array.from(document.querySelectorAll('button,a,[role="button"],[onclick],img'))
                                .find(function(el) {
                                    if (!visible(el)) return false;
                                    var label = textOf(el) + ' ' + norm(el.getAttribute('aria-label')) + ' ' +
                                        norm(el.getAttribute('alt')) + ' ' + norm(el.getAttribute('title'));
                                    var src = norm(el.getAttribute('src'));
                                    return label.includes('person 1') || src.includes('profile1');
                                });
                            if (profile) {
                                var target = profile.closest('button,a,[role="button"],[onclick]') || profile;
                                target.click();
                            }
                        }

                        // The follow-up prompt offers "Continue in Browser".
                        // The site may render it after profile selection, so try again
                        // on subsequent resource callbacks as the DOM updates.
                        var controls = Array.from(document.querySelectorAll('button,a,[role="button"],[tabindex]'));
                        var continueButton = controls.find(function(el) {
                            return visible(el) && textOf(el).includes('continue in browser');
                        });
                        if (continueButton) continueButton.click();
                    } catch (e) {}
                    return document.documentElement ? document.documentElement.outerHTML : '';
                })()""",
                scriptCallback = { raw ->
                    try {
                        val decoded = JSONTokener(raw).nextValue() as? String
                        if (!decoded.isNullOrBlank() && decoded.contains("<html", true)) {
                            renderedHtml.set(decoded)
                        }
                    } catch (_: Exception) {
                        // Ignore snapshots returned before the document exists.
                    }
                },
                timeout = 30_000L
            )
            resolver.resolveUsingWebView(
                url = url,
                referer = "$mainUrl/",
                headers = headers
            ) { false }

            renderedHtml.get()?.let { Jsoup.parse(it, url) }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchSection(section: Section): List<SearchResponse> {
        val staticPage = fetchPage(section.url)
        val staticItems = staticPage?.let { extractCatalog(it, section.url, section.type) }.orEmpty()
        if (staticItems.isNotEmpty()) return staticItems

        // Fall back to the actual browser-rendered catalogue instead of returning
        // an empty category when NetOut's JavaScript has not run in the HTTP response.
        val renderedPage = fetchRenderedPage(section.url) ?: return emptyList()
        return extractCatalog(renderedPage, section.url, section.type)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val selected = sections.firstOrNull { it.url == request.data }
        if (selected != null && selected.title != "Home") {
            val items = fetchSection(selected)
            return newHomePageResponse(
                listOf(HomePageList(selected.title, items)),
                hasNext = false
            )
        }

        // Home combines the real public catalogue shelves instead of showing
        // only the hero item returned by /home.
        val catalogueSections = sections.filter { it.title != "Home" }
        val rows = catalogueSections.mapNotNull { section ->
            val items = fetchSection(section)
            if (items.isEmpty()) null else HomePageList(section.title, items)
        }
        return newHomePageResponse(rows, hasNext = false)
    }

    private fun normalize(value: String): String = value.lowercase()
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    override suspend fun search(query: String): List<SearchResponse> {
        val term = normalize(query)
        if (term.length < 2) return emptyList()

        val results = linkedMapOf<String, SearchResponse>()

        // Try the site's public search routes first. If its search UI is client-side,
        // the category pages below still provide a title-matching fallback.
        val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val searchUrls = listOf(
            "$mainUrl/search?q=$encoded",
            "$mainUrl/search?query=$encoded",
            "$mainUrl/search?keyword=$encoded"
        )
        searchUrls.forEach { url ->
            val doc = fetchPage(url) ?: return@forEach
            extractCatalog(doc, url, TvType.Movie).forEach { item ->
                val key = item.url.substringBefore('?').trimEnd('/')
                if (normalize(item.name).contains(term)) results[key] = item
            }
        }

        // Scan the visible public shelves so search works even if the search
        // interface itself is rendered entirely by client-side JavaScript.
        sections.forEach { section ->
            fetchSection(section).forEach { item ->
                val title = normalize(item.name)
                if (title.contains(term) || term.split(' ').filter { it.length > 1 }.all(title::contains)) {
                    results[item.url.substringBefore('?').trimEnd('/')] = item
                }
            }
        }
        return results.values.toList()
    }

    override suspend fun load(url: String): LoadResponse {
        val page = fetchPage(url)
        val title = page?.selectFirst("meta[property=og:title]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: page?.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: page?.title()?.takeIf { it.isNotBlank() }
            ?: "NetOut"
        val poster = page?.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.startsWith("http") }
        val description = page?.selectFirst("meta[name=description]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: page?.selectFirst("[class*=description],[class*=overview],[class*=plot]")?.text().orEmpty()

        val episodes = linkedMapOf<String, Episode>()
        page?.select("a[href]")?.forEach { anchor ->
            val href = absoluteUrl(anchor.attr("href"), url) ?: return@forEach
            if (href.trimEnd('/') == url.trimEnd('/')) return@forEach
            val label = sequenceOf(anchor.text(), anchor.attr("title"),
                anchor.selectFirst("img")?.attr("alt").orEmpty())
                .map { it.trim().replace(Regex("\\s+"), " ") }
                .firstOrNull { it.isNotBlank() } ?: return@forEach
            val path = try { URI(href).path.orEmpty().lowercase() } catch (_: Exception) { "" }
            val looksLikeEpisode = Regex("(?i)(episode|ep)[\\s._-]*\\d+").containsMatchIn(label) ||
                Regex("(?i)s\\d{1,2}e\\d{1,3}").containsMatchIn(label) ||
                path.contains("/episode") || path.contains("/watch/")
            if (looksLikeEpisode) episodes[href] = newEpisode(href).apply { name = label }
        }

        val path = try { URI(url).path.orEmpty().lowercase() } catch (_: Exception) { url.lowercase() }
        val pageText = page?.text().orEmpty()
        val isSeries = path.contains("/tv") || path.contains("/anime") ||
            pageText.contains("season", true) || pageText.contains("episodes", true) ||
            episodes.isNotEmpty()

        if (isSeries) {
            val episodeList = episodes.values.toList().ifEmpty {
                listOf(newEpisode(url).apply { name = "Watch" })
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodeList) {
                posterUrl = poster
                plot = description
            }
        }
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            posterUrl = poster
            plot = description
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val refererHeaders = headers + mapOf("Referer" to data)
        val mediaPattern = Regex("""(?i).*\\.(?:m3u8|mp4|webm|m4v)(?:[?#].*)?$""")
        val mediaUrls = linkedSetOf<String>()
        val serverUrls = linkedSetOf<String>()

        if (mediaPattern.matches(data)) {
            val type = if (data.substringBefore('?').endsWith(".m3u8", true))
                ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(newExtractorLink("NetOut", "NetOut", data, type) {
                this.referer = data
                this.quality = Qualities.Unknown.value
                this.headers = refererHeaders
            })
            return true
        }

        // Let the site's own player initialize and observe only public media URLs.
        // No DRM, authenticated token, or browser-cookie extraction is attempted.
        if (!isCasting && data.startsWith(mainUrl)) {
            try {
                val result = WebViewResolver(
                    interceptUrl = Regex("""(?!)"""),
                    additionalUrls = listOf(mediaPattern),
                    userAgent = null,
                    useOkhttp = false,
                    timeout = 15_000L
                ).resolveUsingWebView(
                    url = data,
                    referer = "$mainUrl/",
                    headers = refererHeaders
                ) { request ->
                    val candidate = request.url.toString()
                    if (mediaPattern.matches(candidate)) mediaUrls.add(candidate)
                    false
                }
                result.second.forEach { request ->
                    val candidate = request.url.toString()
                    if (mediaPattern.matches(candidate)) mediaUrls.add(candidate)
                }
            } catch (_: Exception) {
                // Static page extraction below remains available as a fallback.
            }
        }

        val page = fetchPage(data)
        page?.select("video[src],source[src],iframe[src],iframe[data-src],a[href],[data-src],[data-url]")?.forEach { element ->
            val raw = sequenceOf(element.attr("src"), element.attr("data-src"),
                element.attr("data-url"), element.attr("href"))
                .firstOrNull { it.isNotBlank() } ?: return@forEach
            val candidate = absoluteUrl(raw, data) ?: raw.takeIf { it.startsWith("https://") } ?: return@forEach
            if (mediaPattern.matches(candidate)) mediaUrls.add(candidate)
            else if (element.tagName() == "iframe" ||
                (element.text() + " " + element.attr("title") + " " + element.className())
                    .contains(Regex("play|watch|server|player", RegexOption.IGNORE_CASE))) {
                serverUrls.add(candidate)
            }
        }

        var found = false
        mediaUrls.forEach { candidate ->
            val type = if (candidate.substringBefore('?').endsWith(".m3u8", true))
                ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(newExtractorLink("NetOut", "NetOut", candidate, type) {
                this.referer = data
                this.quality = Qualities.Unknown.value
                this.headers = refererHeaders
            })
            found = true
        }

        serverUrls.take(6).forEach { server ->
            try {
                if (loadExtractor(server, data, subtitleCallback, callback)) found = true
            } catch (_: Exception) {
                // Continue with other public player links.
            }
        }

        if (found) return true
        return try { loadExtractor(data, mainUrl, subtitleCallback, callback) } catch (_: Exception) { false }
    }
}
