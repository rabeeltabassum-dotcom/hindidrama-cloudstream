package com.example.tapmad

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Element
import java.net.URI
import org.json.JSONObject

/**
 * Tapmad public catalog browser.
 * Category navigation follows Tapmad's public website routes. No subscription
 * tier is used to hide catalog entries; Tapmad itself controls playback access.
 */
class TapmadProvider : MainAPI() {
    override var mainUrl = "https://www.tapmad.com"
    override var name = "Tapmad"
    override var lang = "ur"
    override val hasMainPage = true
    override val usesWebView = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)

    private data class Section(val title: String, val url: String, val type: TvType)

    // Routes confirmed from Tapmad's public navigation/category pages.
    private val sections = listOf(
        Section("Home · Quick Hits / Reels", mainUrl, TvType.Movie),
        Section("Movies", "$mainUrl/entertainment/movies", TvType.Movie),
        Section("Tapmad Exclusive Movies", "$mainUrl/entertainment/movies/tapmad-exclusive/56", TvType.Movie),
        Section("Pakistani Movies", "$mainUrl/shows/pakistani-movies/3", TvType.Movie),
        Section("Hollywood Dubbed Movies", "$mainUrl/shows/hollywood-dubbed-movies/1940", TvType.Movie),
        Section("Shows · Dramas · Originals · Urdu Dubbed", "$mainUrl/entertainment/shows", TvType.TvSeries),
        Section("Kids", "$mainUrl/entertainment/kids", TvType.TvSeries),
        Section("Live TV · Pakistani Interests", "$mainUrl/more/pakistani-interests/69/1", TvType.Live),
        Section("Live TV · Latest Buzz", "$mainUrl/more/get-the-latest-buzz/70/1", TvType.Live),
        Section("Live TV · Everyday Hooks", "$mainUrl/more/everyday-hooks/68/1", TvType.Live),
        Section("Live TV · Reality & Learning", "$mainUrl/more/reality-learning/72/1", TvType.Live),
        Section("Live TV · All", "$mainUrl/live", TvType.Live),
        Section("Sports & Live Events", "$mainUrl/sports", TvType.Live)
    )

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36",
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Origin" to mainUrl,
        "sec-ch-ua" to "\"Chromium\";v=\"120\", \"Google Chrome\";v=\"120\", \"Not_A Brand\";v=\"99\"",
        "sec-ch-ua-mobile" to "?1",
        "sec-ch-ua-platform" to "\"Android\"",
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(*sections.map { it.url to it.title }.toTypedArray())

    private fun absoluteUrl(raw: String, base: String): String? {
        if (raw.isBlank() || raw.startsWith("javascript:", true) || raw.startsWith("data:", true) || raw.startsWith("#")) return null
        return try {
            URI(base).resolve(raw).toString().substringBefore('#').takeIf {
                it.startsWith("$mainUrl/") || it == mainUrl
            }
        } catch (_: Exception) { null }
    }

    private fun inferType(url: String, fallback: TvType): TvType {
        val path = url.lowercase()
        return when {
            // "shows/pakistani-movies" is a movie shelf, so movie routes must win first.
            path.contains("movie") || path.contains("film") -> TvType.Movie
            path.contains("live") || path.contains("channel") || path.contains("sports") || path.contains("sport") || path.contains("/more/") -> TvType.Live
            path.contains("drama") || path.contains("show") || path.contains("series") || path.contains("episode") || path.contains("kids") -> TvType.TvSeries
            else -> fallback
        }
    }

    private fun Element.toCatalogItem(pageUrl: String, fallback: TvType): SearchResponse? {
        val href = absoluteUrl(attr("href"), pageUrl) ?: return null
        val clean = href.trimEnd('/')
        if (clean == pageUrl.trimEnd('/') || sections.any { it.url.trimEnd('/') == clean }) return null

        val image = selectFirst("img")
        val title = sequenceOf(
            attr("title"),
            attr("aria-label"),
            selectFirst("h1,h2,h3,h4,h5,[class*=title]")?.text().orEmpty(),
            image?.attr("alt").orEmpty(),
            text()
        ).map { it.trim().replace(Regex("\\s+"), " ") }
            .firstOrNull { it.length in 2..180 } ?: return null

        val path = URI(href).path.orEmpty().lowercase()
        if (path.startsWith("/legal-center") || path.startsWith("/blog") ||
            path.startsWith("/search") || path.startsWith("/contact") ||
            path.startsWith("/privacy") || path.startsWith("/terms")) return null
        if (image == null && selectFirst("h1,h2,h3,h4,h5,[class*=title]") == null &&
            text().trim().length > 90) return null

        val type = inferType(href, fallback)
        val item = when (type) {
            TvType.Live -> newMovieSearchResponse(title, href, TvType.Live)
            TvType.TvSeries -> newTvSeriesSearchResponse(title, href, TvType.TvSeries)
            else -> newMovieSearchResponse(title, href, TvType.Movie)
        }
        item.posterUrl = image?.let {
            sequenceOf(it.attr("data-src"), it.attr("data-lazy-src"), it.attr("data-original"), it.attr("src"))
                .mapNotNull { raw -> absoluteUrl(raw, pageUrl) }.firstOrNull()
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

    /**
     * Turn the site's own visible content headings into CloudStream rows.
     * This lets headings such as Originals / Must-Watch Dramas / For The Kids
     * retain their category names instead of flattening the whole page.
     */
    private fun extractHeadingRows(
        doc: org.jsoup.nodes.Document,
        pageUrl: String,
        fallback: TvType
    ): List<HomePageList> {
        val rows = linkedMapOf<String, HomePageList>()
        doc.select("h1,h2,h3,h4,[role=heading]").forEach { heading ->
            val label = heading.text().trim().replace(Regex("\\s+"), " ")
            if (label.length !in 2..70) return@forEach
            var container: Element? = heading.parent()
            var chosen: Element? = null
            repeat(5) {
                val current = container ?: return@repeat
                val marker = (current.className() + " " + current.id()).lowercase()
                if ((marker.contains("section") || marker.contains("slider") ||
                    marker.contains("swiper") || marker.contains("carousel") ||
                    marker.contains("row") || marker.contains("grid")) &&
                    current.select("a[href]").isNotEmpty()) {
                    chosen = current
                    return@forEach
                }
                container = current.parent()
            }
            val scope = chosen ?: heading.parent()
            val items = linkedMapOf<String, SearchResponse>()
            scope?.select("a[href]")?.forEach { anchor ->
                val item = anchor.toCatalogItem(pageUrl, fallback) ?: return@forEach
                items[item.url.substringBefore('?').trimEnd('/')] = item
            }
            if (items.isNotEmpty()) rows[label] = HomePageList(label, items.values.toList())
        }
        return rows.values.toList()
    }

    private suspend fun fetchPage(url: String): org.jsoup.nodes.Document? = try {
        val response = app.get(url, headers = headers)
        if (response.isSuccessful) response.document else null
    } catch (_: Exception) { null }

    private fun sectionSources(section: Section): List<Pair<String, TvType>> {
        return when (section.url) {
            "$mainUrl/entertainment/movies" -> listOf(
                section.url to TvType.Movie,
                "$mainUrl/entertainment/movies/tapmad-exclusive/56" to TvType.Movie,
                "$mainUrl/shows/pakistani-movies/3" to TvType.Movie,
                "$mainUrl/shows/hollywood-dubbed-movies/1940" to TvType.Movie
            )
            "$mainUrl/entertainment/shows" -> listOf(
                section.url to TvType.TvSeries
            )
            "$mainUrl/more/pakistani-interests/69/1" -> listOf(
                section.url to TvType.Live,
                "$mainUrl/more/get-the-latest-buzz/70/1" to TvType.Live,
                "$mainUrl/more/everyday-hooks/68/1" to TvType.Live,
                "$mainUrl/more/reality-learning/72/1" to TvType.Live
            )
            else -> listOf(section.url to section.type)
        }
    }

    /**
     * Supplement the sports shelf with public match metadata from the playlist
     * project. It contains schedules/posters/IDs, not stream URLs or credentials.
     * The Tapmad watch page remains the playback authority.
     */
    private suspend fun fetchSportsFeed(): List<SearchResponse> {
        val feedUrl = "https://raw.githubusercontent.com/sm-monirulislam/Tapmad_Auto_Update_Playlist/main/tapmad_data.json"
        return try {
            val response = app.get(feedUrl, headers = headers)
            if (!response.isSuccessful) return emptyList()
            val root = JSONObject(response.text)
            val matches = root.optJSONArray("matches") ?: return emptyList()
            val results = linkedMapOf<String, SearchResponse>()
            for (i in 0 until matches.length()) {
                val match = matches.optJSONObject(i) ?: continue
                val title = match.optString("title").trim()
                val slug = match.optString("seo_title").trim()
                val entityId = match.optLong("content_entity_id", 0L)
                if (title.isBlank() || slug.isBlank() || entityId <= 0L) continue
                val url = "$mainUrl/watch/$slug/$entityId"
                val item = newMovieSearchResponse(title, url, TvType.Live)
                item.posterUrl = match.optString("thumbnail").takeIf { it.startsWith("https://") }
                results[url] = item
            }
            results.values.toList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchSection(section: Section): List<SearchResponse> {
        val items = linkedMapOf<String, SearchResponse>()
        sectionSources(section).forEach { (sourceUrl, sourceType) ->
            val doc = fetchPage(sourceUrl) ?: return@forEach
            extractCatalog(doc, sourceUrl, sourceType).forEach { item ->
                items[item.url.substringBefore('?').trimEnd('/')] = item
            }

            // Follow only public category shelves, not every individual watch page.
            val discovered = doc.select("a[href]").mapNotNull { anchor ->
                val childUrl = absoluteUrl(anchor.attr("href"), sourceUrl) ?: return@mapNotNull null
                val path = URI(childUrl).path.orEmpty().lowercase()
                val categoryLike = path.startsWith("/entertainment/") ||
                    path.startsWith("/more/") ||
                    (path.startsWith("/shows/") &&
                        listOf("movie", "drama", "dubbed", "original", "kids").any { path.contains(it) })
                if (!categoryLike || path.startsWith("/watch/") ||
                    childUrl.trimEnd('/') == sourceUrl.trimEnd('/') ||
                    sectionSources(section).any { it.first.trimEnd('/') == childUrl.trimEnd('/') }) {
                    null
                } else childUrl
            }.distinct().take(8)

            discovered.forEach { childUrl ->
                val child = fetchPage(childUrl) ?: return@forEach
                extractCatalog(child, childUrl, inferType(childUrl, sourceType)).forEach { item ->
                    items.putIfAbsent(item.url.substringBefore('?').trimEnd('/'), item)
                }
            }
        }
        if (section.url == "$mainUrl/sports") {
            fetchSportsFeed().forEach { item ->
                items.putIfAbsent(item.url.substringBefore('?').trimEnd('/'), item)
            }
        }
        return items.values.toList()
    }

    private fun mergeRows(
        title: String,
        headingRows: List<HomePageList>,
        allItems: List<SearchResponse>
    ): List<HomePageList> {
        val rows = linkedMapOf<String, HomePageList>()
        headingRows.forEach { row ->
            if (row.list.isNotEmpty()) rows[row.name] = row
        }
        // Keep cards found by the category crawler even when the page has headings.
        if (allItems.isNotEmpty()) {
            val existing = rows.values.flatMap { it.list }.map { it.url.trimEnd('/') }.toSet()
            val remaining = allItems.filter { it.url.trimEnd('/') !in existing }
            if (remaining.isNotEmpty()) rows[title] = HomePageList(title, remaining)
        }
        if (rows.isEmpty()) rows[title] = HomePageList(title, allItems)
        return rows.values.toList()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val selected = sections.firstOrNull { it.url == request.data }
        if (selected != null) {
            val doc = fetchPage(selected.url)
            val headingRows = doc?.let { extractHeadingRows(it, selected.url, selected.type) }.orEmpty()
            val allItems = fetchSection(selected)
            return newHomePageResponse(mergeRows(selected.title, headingRows, allItems), hasNext = false)
        }

        val rows = mutableListOf<HomePageList>()
        sections.forEach { section ->
            val doc = fetchPage(section.url)
            val headingRows = doc?.let { extractHeadingRows(it, section.url, section.type) }.orEmpty()
            val allItems = fetchSection(section)
            rows.addAll(mergeRows(section.title, headingRows, allItems))
        }
        return newHomePageResponse(rows, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim()
        if (term.length < 2) return emptyList()
        // Normalize punctuation/spacing so user queries still match Tapmad titles
        // when the title uses different separators or repeated whitespace.
        fun normalizeSearchText(value: String): String =
            value.lowercase()
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
                .replace(Regex("\\s+"), " ")

        val normalizedTerm = normalizeSearchText(term)
        val queryWords = normalizedTerm.split(' ').filter { it.length > 1 }
        val found = linkedMapOf<String, SearchResponse>()
        sections.forEach { section ->
            fetchSection(section).forEach { item ->
                val title = normalizeSearchText(item.name)
                val matches = title.contains(normalizedTerm) ||
                    (queryWords.isNotEmpty() && queryWords.all { title.contains(it) })
                if (matches) {
                    found[item.url.substringBefore('?').trimEnd('/')] = item
                }
            }
        }
        return found.values.toList()
    }

    override suspend fun load(url: String): LoadResponse {
        val page = fetchPage(url)
        val title = page?.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: page?.title()?.takeIf { it.isNotBlank() } ?: "Tapmad"
        val poster = page?.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
        val description = page?.selectFirst("meta[name=description]")?.attr("content").orEmpty()

        // Tapmad uses /watch/ for both movies and channel/show detail pages.
        // Do not classify every /watch/ URL as Live; use page evidence instead.
        val episodeRows = linkedMapOf<String, Episode>()
        page?.select("a[href]")?.forEach { anchor ->
            val href = absoluteUrl(anchor.attr("href"), url) ?: return@forEach
            if (href.trimEnd('/') == url.trimEnd('/')) return@forEach
            val label = sequenceOf(anchor.text(), anchor.attr("title"), anchor.selectFirst("img")?.attr("alt").orEmpty())
                .map { it.trim().replace(Regex("\\s+"), " ") }
                .firstOrNull { it.isNotBlank() } ?: return@forEach
            val path = URI(href).path.orEmpty().lowercase()
            val episodeMatch = Regex("(?i)(?:episode|ep)[\\s._-]*(\\d+)").find(label)
                ?: Regex("(?i)(?:episode|ep)[\\s._-]*(\\d+)").find(path)
            val seasonEpisode = Regex("(?i)s\\d{1,2}e\\d{1,3}").containsMatchIn(label + " " + path)
            val episodeCard = anchor.parents().take(4).any {
                (it.className() + " " + it.id()).contains("episode", true)
            }
            if (episodeMatch != null || seasonEpisode || episodeCard || path.contains("/episode/")) {
                episodeRows[href] = newEpisode(href).apply { name = label }
            }
        }

        val pageText = page?.text().orEmpty()
        val isChannel = url.contains("pakistani-interests", true) ||
            pageText.contains("TV channel", true) ||
            pageText.contains("broadcasting from", true)
        val type = if (isChannel) TvType.Live else inferType(url, TvType.Movie)
        if (type == TvType.TvSeries) {
            val episodes = episodeRows.values.toList().ifEmpty {
                listOf(newEpisode(url).apply { name = "Watch" })
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                plot = description
                posterUrl = poster
            }
        }
        if (type == TvType.Live) {
            return newLiveStreamLoadResponse(title, url, url) {
                plot = description
                posterUrl = poster
            }
        }
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            plot = description
            posterUrl = poster
        }
    }

    // Public playback resolution: direct media, page metadata, server tabs and registered extractors.
    // This provider does not intercept authenticated WebView cookies or DRM sessions.
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val streamHeaders = headers + mapOf("Referer" to data, "Origin" to mainUrl)
        val mediaCandidates = linkedSetOf<String>()
        val serverCandidates = linkedSetOf<String>()

        // Step 1: let Tapmad's public watch page initialize in CloudStream's
        // off-screen WebView, then observe public media requests made by its player.
        // We keep only media URLs; browser Cookie/Authorization headers are never
        // copied into the returned ExtractorLink.
        if (!isCasting && data.startsWith("https://www.tapmad.com/watch/")) {
            try {
                val mediaRequestPattern = Regex(
                    """(?i).*\.(?:m3u8|mpd|mp4)(?:[?#].*)?$"""
                )
                val browserResult = WebViewResolver(
                    interceptUrl = Regex("""(?!)"""),
                    additionalUrls = listOf(mediaRequestPattern),
                    userAgent = null,
                    useOkhttp = false,
                    timeout = 12_000L
                ).resolveUsingWebView(
                    url = data,
                    referer = "$mainUrl/",
                    headers = streamHeaders
                ) { request ->
                    val requestedUrl = request.url.toString()
                    if (mediaRequestPattern.matches(requestedUrl)) {
                        mediaCandidates.add(requestedUrl)
                    }
                    false
                }
                browserResult.second.forEach { request ->
                    val requestedUrl = request.url.toString()
                    if (mediaRequestPattern.matches(requestedUrl)) {
                        mediaCandidates.add(requestedUrl)
                    }
                }
            } catch (_: Exception) {
                // Keep the static resolver below as a fallback if WebView is unavailable.
            }
        }

        fun resolveHttp(raw: String, base: String): String? {
            val value = raw.trim().replace("\\/", "/").replace("&amp;", "&")
            if (value.isBlank() || value.startsWith("javascript:", true) ||
                value.startsWith("data:", true) || value.startsWith("#")) return null
            return try {
                URI(base).resolve(value).toString().substringBefore('#')
                    .takeIf { it.startsWith("https://") || it.startsWith("http://") }
            } catch (_: Exception) { null }
        }

        fun isDirectMedia(url: String): Boolean =
            Regex("""(?i)\.(?:mp4|m3u8|mpd|mkv|webm|mov|m4v)(?:$|[?#])|videoplayback|/get_file/|mime=video""")
                .containsMatchIn(url)

        if (isDirectMedia(data)) {
            mediaCandidates.add(data)
        } else {
            // Step 2: a tiny byte-range sniff on the supplied URL before treating it as a page.
            val rangeProbe = try {
                app.get(data, headers = streamHeaders + mapOf("Range" to "bytes=0-2047"))
            } catch (_: Exception) { null }
            val rangeSample = rangeProbe?.takeIf { it.isSuccessful }?.text?.take(4096).orEmpty()
            when {
                rangeSample.contains("#EXTM3U") -> {
                    callback(newExtractorLink("Tapmad", "Tapmad", data, ExtractorLinkType.M3U8) {
                        this.referer = data
                        this.quality = Qualities.Unknown.value
                        this.headers = streamHeaders
                    })
                    return true
                }
                rangeSample.contains("<MPD", true) && !rangeSample.contains("ContentProtection", true) -> {
                    callback(newExtractorLink("Tapmad", "Tapmad", data, ExtractorLinkType.DASH) {
                        this.referer = data
                        this.quality = Qualities.Unknown.value
                        this.headers = streamHeaders
                    })
                    return true
                }
                rangeSample.contains("ftyp") -> {
                    callback(newExtractorLink("Tapmad", "Tapmad", data, ExtractorLinkType.VIDEO) {
                        this.referer = data
                        this.quality = Qualities.Unknown.value
                        this.headers = streamHeaders
                    })
                    return true
                }
            }
            val page = fetchPage(data)

            // Public OpenGraph/Twitter/JSON-LD media metadata exposed in the page source.
            page?.select("meta[property=og:video], meta[property=og:video:url], meta[name=twitter:player:stream], meta[itemprop=contentUrl]")?.forEach { meta ->
                val raw = meta.attr("content").ifBlank { meta.attr("href") }
                resolveHttp(raw, data)?.let { url ->
                    if (isDirectMedia(url)) mediaCandidates.add(url) else serverCandidates.add(url)
                }
            }
            page?.select("script[type=application/ld+json]")?.forEach { script ->
                val json = script.data().ifBlank { script.html() }
                Regex("""["'](?:contentUrl|contentURL|embedUrl|embedURL)["']\s*:\s*["']([^"']+)["']""")
                    .findAll(json).forEach { match ->
                        val url = resolveHttp(match.groupValues[1], data) ?: return@forEach
                        if (isDirectMedia(url)) mediaCandidates.add(url) else serverCandidates.add(url)
                    }
            }

            page?.select("video[src], source[src], iframe[src], iframe[data-src], video[data-src], source[data-src]")?.forEach { element ->
                val raw = element.attr("src").ifBlank { element.attr("data-src") }
                resolveHttp(raw, data)?.let { url ->
                    if (isDirectMedia(url)) mediaCandidates.add(url) else serverCandidates.add(url)
                }
            }

            // Server tabs commonly expose links via anchors or data-url/data-src attributes.
            page?.select("a[href], [data-url], [data-src], [data-href]")?.forEach { element ->
                val label = (element.text() + " " + element.attr("title") + " " +
                    element.attr("aria-label") + " " + element.className()).lowercase()
                val raw = sequenceOf(
                    element.attr("href"), element.attr("data-url"),
                    element.attr("data-src"), element.attr("data-href")
                ).firstOrNull { it.isNotBlank() } ?: return@forEach
                val url = resolveHttp(raw, data) ?: return@forEach
                if (isDirectMedia(url)) {
                    mediaCandidates.add(url)
                } else if (label.contains("server") || label.contains("player") ||
                    label.contains("watch") || label.contains("play") ||
                    label.contains("embed") || element.tagName() == "iframe") {
                    serverCandidates.add(url)
                }
            }

            val html = page?.html().orEmpty()
                .replace("\\/", "/")
                .replace("\\u0026", "&")
                .replace("&amp;", "&")

            // Pick up public media URLs embedded in page source.
            Regex(
                """https?://[^"'\s<>]+?\.(?:mp4|m3u8|mpd|mkv|webm|mov|m4v)(?:\?[^"'\s<>]*)?""",
                RegexOption.IGNORE_CASE
            ).findAll(html).forEach { match ->
                mediaCandidates.add(match.value.trimEnd(',', ';', ')', ']'))
            }

            // Server-tab hrefs may be written in script/data attributes instead of normal anchors.
            Regex("""["']((?:https?:)?//[^"'\s<>]+|/(?:embed|player|watch|video)/[^"'\s<>]+)["']""")
                .findAll(html).forEach { match ->
                    val url = resolveHttp(match.groupValues[1], data) ?: return@forEach
                    if (!isDirectMedia(url) && !url.contains("doubleclick", true) &&
                        !url.contains("googlesyndication", true)) serverCandidates.add(url)
                }

            // Tapmad can keep player configuration in inline JSON or public JS bundles.
            // Inspect a small number of same-page script assets for openly exposed media URLs.
            val scriptAssets = page?.select("script[src]")?.mapNotNull { script ->
                resolveHttp(script.attr("src"), data)
            }?.distinct()?.take(6).orEmpty()
            val playerConfigPattern = Regex(
                """(?i)["'](?:src|file|url|hls|dash|stream|video|manifest|playback_url|stream_url|video_url)["']\s*[:=]\s*["']([^"']+)["']"""
            )
            val scriptBodies = mutableListOf<String>()
            page?.select("script:not([src])")?.forEach { script ->
                val body = script.data().ifBlank { script.html() }
                if (body.isNotBlank()) scriptBodies.add(body)
            }
            scriptAssets.forEach { scriptUrl ->
                try {
                    val response = app.get(scriptUrl, headers = streamHeaders)
                    if (response.isSuccessful) scriptBodies.add(response.text.take(1_500_000))
                } catch (_: Exception) { }
            }
            scriptBodies.forEach { scriptBody ->
                val normalized = scriptBody.replace("\\\\/", "/")
                    .replace("\\u0026", "&").replace("&amp;", "&")
                playerConfigPattern.findAll(normalized).forEach { match ->
                    val candidate = resolveHttp(match.groupValues[1], data) ?: return@forEach
                    if (isDirectMedia(candidate)) mediaCandidates.add(candidate)
                    else {
                        val path = try { URI(candidate).path.orEmpty().lowercase() } catch (_: Exception) { "" }
                        if (path.contains("embed") || path.contains("player") ||
                            path.contains("watch") || path.contains("video")) serverCandidates.add(candidate)
                    }
                }
                Regex(
                    """https?://[^"'\s<>]+?\.(?:mp4|m3u8|mpd|mkv|webm|mov|m4v)(?:\?[^"'\s<>]*)?""",
                    RegexOption.IGNORE_CASE
                ).findAll(normalized).forEach { match ->
                    mediaCandidates.add(match.value.trimEnd(',', ';', ')', ']'))
                }
            }
        }

        var found = false
        val initiallyFoundMedia = mediaCandidates.toSet()
        mediaCandidates.forEach { candidate ->
            val lower = candidate.substringBefore('?').lowercase()
            when {
                lower.endsWith(".mp4") || lower.endsWith(".mkv") ||
                    lower.endsWith(".webm") || lower.endsWith(".mov") ||
                    lower.endsWith(".m4v") -> {
                    callback(newExtractorLink("Tapmad", "Tapmad", candidate, ExtractorLinkType.VIDEO) {
                        this.referer = data
                        this.quality = Qualities.Unknown.value
                        this.headers = streamHeaders
                    })
                    found = true
                }
                lower.endsWith(".mpd") -> {
                    val manifest = try { app.get(candidate, headers = streamHeaders) } catch (_: Exception) { null }
                    val body = manifest?.takeIf { it.isSuccessful }?.text.orEmpty()
                    if (body.contains("<MPD", true) && !body.contains("ContentProtection", true)) {
                        callback(newExtractorLink("Tapmad", "Tapmad", candidate, ExtractorLinkType.DASH) {
                            this.referer = data
                            this.quality = Qualities.Unknown.value
                            this.headers = streamHeaders
                        })
                        found = true
                    }
                }
                lower.endsWith(".m3u8") -> {
                    val master = try { app.get(candidate, headers = streamHeaders) } catch (_: Exception) { null }
                    val body = master?.takeIf { it.isSuccessful }?.text.orEmpty()
                    if (body.contains("#EXTM3U")) {
                        val variants = linkedSetOf<String>()
                        if (body.contains("#EXT-X-STREAM-INF", true)) {
                            val lines = body.lines()
                            for (i in lines.indices) {
                                if (!lines[i].startsWith("#EXT-X-STREAM-INF", true)) continue
                                val uri = lines.drop(i + 1).firstOrNull {
                                    it.isNotBlank() && !it.trimStart().startsWith("#")
                                } ?: continue
                                try { variants.add(URI(candidate).resolve(uri.trim()).toString()) }
                                catch (_: Exception) { }
                            }
                        }
                        val playable = if (variants.isEmpty()) listOf(candidate) else variants.filter { variant ->
                            val probe = try { app.get(variant, headers = streamHeaders) } catch (_: Exception) { null }
                            probe?.isSuccessful == true && probe.text.contains("#EXTM3U")
                        }
                        playable.forEach { variant ->
                            callback(newExtractorLink("Tapmad", "Tapmad", variant, ExtractorLinkType.M3U8) {
                                this.referer = data
                                this.quality = Qualities.Unknown.value
                                this.headers = streamHeaders
                            })
                            found = true
                        }
                    }
                }
            }
        }

        // Follow a small number of public server-tab/embed pages, then pass each host
        // to CloudStream's registered extractors (including supported Lulu-like hosts).
        val discoveredServers = serverCandidates.toList().take(8)
        discoveredServers.forEach { serverUrl ->
            try {
                if (loadExtractor(serverUrl, data, subtitleCallback, callback)) found = true
            } catch (_: Exception) { }

            // Some server tabs are public wrapper pages that expose a second iframe/media URL.
            val embedPage = fetchPage(serverUrl)
            embedPage?.select("video[src], source[src], iframe[src], iframe[data-src], a[href], [data-url], [data-src]")?.forEach { element ->
                val raw = sequenceOf(element.attr("src"), element.attr("data-src"),
                    element.attr("data-url"), element.attr("href")).firstOrNull { it.isNotBlank() }
                    ?: return@forEach
                val nested = resolveHttp(raw, serverUrl) ?: return@forEach
                if (isDirectMedia(nested)) mediaCandidates.add(nested)
                else if (nested != serverUrl && serverCandidates.size < 16) serverCandidates.add(nested)
            }
            embedPage?.select("meta[property=og:video], meta[property=og:video:url], meta[name=twitter:player:stream]")?.forEach { meta ->
                resolveHttp(meta.attr("content"), serverUrl)?.let { mediaCandidates.add(it) }
            }
        }

        // Process direct media discovered in nested public embed wrappers.
        mediaCandidates.toList().filterNot { it in initiallyFoundMedia }.forEach { candidate ->
            val lower = candidate.substringBefore('?').lowercase()
            when {
                lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") ||
                    lower.endsWith(".mov") || lower.endsWith(".m4v") -> {
                    callback(newExtractorLink("Tapmad", "Tapmad", candidate, ExtractorLinkType.VIDEO) {
                        this.referer = data; this.quality = Qualities.Unknown.value; this.headers = streamHeaders
                    }); found = true
                }
                lower.endsWith(".m3u8") -> {
                    val manifest = try { app.get(candidate, headers = streamHeaders) } catch (_: Exception) { null }
                    val body = manifest?.takeIf { it.isSuccessful }?.text.orEmpty()
                    if (body.contains("#EXTM3U")) {
                        callback(newExtractorLink("Tapmad", "Tapmad", candidate, ExtractorLinkType.M3U8) {
                            this.referer = data; this.quality = Qualities.Unknown.value; this.headers = streamHeaders
                        }); found = true
                    }
                }
                lower.endsWith(".mpd") -> {
                    val manifest = try { app.get(candidate, headers = streamHeaders) } catch (_: Exception) { null }
                    val body = manifest?.takeIf { it.isSuccessful }?.text.orEmpty()
                    if (body.contains("<MPD", true) && !body.contains("ContentProtection", true)) {
                        callback(newExtractorLink("Tapmad", "Tapmad", candidate, ExtractorLinkType.DASH) {
                            this.referer = data; this.quality = Qualities.Unknown.value; this.headers = streamHeaders
                        }); found = true
                    }
                }
                else -> {
                    val sample = try {
                        app.get(candidate, headers = streamHeaders + mapOf("Range" to "bytes=0-2047"))
                    } catch (_: Exception) { null }
                    val body = sample?.takeIf { it.isSuccessful }?.text?.take(4096).orEmpty()
                    when {
                        body.contains("#EXTM3U") -> {
                            callback(newExtractorLink("Tapmad", "Tapmad", candidate, ExtractorLinkType.M3U8) {
                                this.referer = data; this.quality = Qualities.Unknown.value; this.headers = streamHeaders
                            }); found = true
                        }
                        body.contains("<MPD", true) && !body.contains("ContentProtection", true) -> {
                            callback(newExtractorLink("Tapmad", "Tapmad", candidate, ExtractorLinkType.DASH) {
                                this.referer = data; this.quality = Qualities.Unknown.value; this.headers = streamHeaders
                            }); found = true
                        }
                        body.contains("ftyp") -> {
                            callback(newExtractorLink("Tapmad", "Tapmad", candidate, ExtractorLinkType.VIDEO) {
                                this.referer = data; this.quality = Qualities.Unknown.value; this.headers = streamHeaders
                            }); found = true
                        }
                    }
                }
            }
        }

        // Try newly discovered nested server pages too, avoiding repeat attempts.
        serverCandidates.toList().filterNot { it in discoveredServers }.take(8).forEach { nestedServer ->
            try {
                if (loadExtractor(nestedServer, data, subtitleCallback, callback)) found = true
            } catch (_: Exception) { }
        }

        // If a candidate is extensionless, use a bounded Range request to identify media by response.
        serverCandidates.toList().take(4).forEach { candidate ->
            val probe = try {
                app.get(candidate, headers = streamHeaders + mapOf("Range" to "bytes=0-2047"))
            } catch (_: Exception) { null }
            val sample = probe?.takeIf { it.isSuccessful }?.text?.take(4096).orEmpty()
            when {
                sample.contains("#EXTM3U") -> {
                    callback(newExtractorLink("Tapmad", "Tapmad", candidate, ExtractorLinkType.M3U8) {
                        this.referer = data
                        this.quality = Qualities.Unknown.value
                        this.headers = streamHeaders
                    }); found = true
                }
                sample.contains("<MPD", true) && !sample.contains("ContentProtection", true) -> {
                    callback(newExtractorLink("Tapmad", "Tapmad", candidate, ExtractorLinkType.DASH) {
                        this.referer = data
                        this.quality = Qualities.Unknown.value
                        this.headers = streamHeaders
                    }); found = true
                }
                sample.contains("ftyp") -> {
                    callback(newExtractorLink("Tapmad", "Tapmad", candidate, ExtractorLinkType.VIDEO) {
                        this.referer = data
                        this.quality = Qualities.Unknown.value
                        this.headers = streamHeaders
                    }); found = true
                }
            }
        }

        if (found) return true
        return try { loadExtractor(data, mainUrl, subtitleCallback, callback) } catch (_: Exception) { false }
    }
}
