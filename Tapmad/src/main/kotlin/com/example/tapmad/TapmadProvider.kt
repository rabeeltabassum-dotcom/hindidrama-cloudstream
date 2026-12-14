package com.example.tapmad

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Element
import java.net.URI

/**
 * Public Tapmad catalog browser.
 * Lists public catalog entries without trying to predict their subscription tier.
 * Playback is left to Tapmad's official app/player and its own access checks.
 */
class TapmadProvider : MainAPI() {
    override var mainUrl = "https://www.tapmad.com"
    override var name = "Tapmad"
    override var lang = "ur"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)

    private data class Section(val title: String, val url: String, val type: TvType)

    private val sections = listOf(
        Section("Tapmad Home", mainUrl, TvType.Movie),
        Section("Movies", "$mainUrl/entertainment/movies", TvType.Movie),
        Section("Entertainment", "$mainUrl/entertainment", TvType.TvSeries),
        Section("Live TV", "$mainUrl/live", TvType.Live),
        Section("Sports & Live Events", "$mainUrl/sports", TvType.Live)
    )

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(
        sections[0].url to sections[0].title,
        sections[1].url to sections[1].title,
        sections[2].url to sections[2].title,
        sections[3].url to sections[3].title,
        sections[4].url to sections[4].title
    )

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
            path.contains("live") || path.contains("channel") || path.contains("sports") || path.contains("watch/") -> TvType.Live
            path.contains("drama") || path.contains("show") || path.contains("series") || path.contains("episode") -> TvType.TvSeries
            path.contains("movie") || path.contains("film") -> TvType.Movie
            else -> fallback
        }
    }

    private fun Element.cardTitle(): String {
        val image = selectFirst("img")
        return sequenceOf(
            attr("title"),
            attr("aria-label"),
            selectFirst("h1,h2,h3,h4,h5,[class*=title]")?.text().orEmpty(),
            image?.attr("alt").orEmpty(),
            text()
        ).map { it.trim().replace(Regex("\\s+"), " ") }
            .firstOrNull { it.length >= 2 && it.length <= 180 }.orEmpty()
    }

    private fun extractCatalog(doc: org.jsoup.nodes.Document, pageUrl: String, fallback: TvType): List<SearchResponse> {
        val found = linkedMapOf<String, SearchResponse>()
        doc.select("a[href]").forEach { anchor ->
            val href = absoluteUrl(anchor.attr("href"), pageUrl) ?: return@forEach
            val clean = href.trimEnd('/')
            if (clean == pageUrl.trimEnd('/') || sections.any { it.url.trimEnd('/') == clean }) return@forEach

            val title = anchor.cardTitle()
            if (title.isBlank()) return@forEach

            // Ignore obvious utility/navigation links, but do not inspect or filter
            // FREE/PREMIUM labels. The title and public detail URL are catalog data.
            val path = URI(href).path.orEmpty().lowercase()
            if (path in listOf("/legal-center", "/blog", "/search", "/contact-us", "/privacy-policy", "/terms")) return@forEach
            if (anchor.selectFirst("img") == null && anchor.selectFirst("h1,h2,h3,h4,h5,[class*=title]") == null && anchor.text().trim().length > 90) return@forEach

            val type = inferType(href, fallback)
            val response = when (type) {
                TvType.Live -> newMovieSearchResponse(title, href, TvType.Live)
                TvType.TvSeries -> newTvSeriesSearchResponse(title, href, TvType.TvSeries)
                else -> newMovieSearchResponse(title, href, TvType.Movie)
            }
            response.posterUrl = anchor.selectFirst("img")?.let { img ->
                sequenceOf(img.attr("data-src"), img.attr("data-lazy-src"), img.attr("data-original"), img.attr("src"))
                    .mapNotNull { absoluteUrl(it, pageUrl) }.firstOrNull()
            }
            found[clean] = response
        }
        return found.values.toList()
    }

    private suspend fun fetchPage(url: String): org.jsoup.nodes.Document? = try {
        val response = app.get(url, headers = headers)
        if (response.isSuccessful) response.document else null
    } catch (_: Exception) { null }

    private suspend fun fetchSection(section: Section): List<SearchResponse> {
        val doc = fetchPage(section.url) ?: return emptyList()
        val items = linkedMapOf<String, SearchResponse>()
        extractCatalog(doc, section.url, section.type).forEach { items[it.url.substringBefore('?').trimEnd('/')] = it }

        // Discover additional public catalog/category pages linked from Tapmad itself.
        val discovered = doc.select("a[href]").mapNotNull { anchor ->
            val url = absoluteUrl(anchor.attr("href"), section.url) ?: return@mapNotNull null
            val path = URI(url).path.orEmpty().lowercase()
            val relevant = listOf("entertain", "movie", "drama", "show", "series", "live", "sport", "channel", "kids", "music")
                .any { path.contains(it) }
            if (!relevant || url.trimEnd('/') == section.url.trimEnd('/') || sections.any { it.url.trimEnd('/') == url.trimEnd('/') }) null
            else url
        }.distinct().take(20)

        discovered.forEach { url ->
            val child = fetchPage(url) ?: return@forEach
            extractCatalog(child, url, inferType(url, section.type)).forEach { item ->
                items.putIfAbsent(item.url.substringBefore('?').trimEnd('/'), item)
            }
        }
        return items.values.toList()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val selected = sections.firstOrNull { it.url == request.data }
        if (selected != null) {
            return newHomePageResponse(HomePageList(selected.title, fetchSection(selected)), hasNext = false)
        }
        val rows = sections.map { section -> HomePageList(section.title, fetchSection(section)) }
        return newHomePageResponse(rows, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim()
        if (term.length < 2) return emptyList()
        val found = linkedMapOf<String, SearchResponse>()
        sections.forEach { section ->
            fetchSection(section).forEach { item ->
                if (item.name.contains(term, ignoreCase = true)) {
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
        val type = inferType(url, TvType.Movie)
        return when (type) {
            TvType.TvSeries -> newTvSeriesLoadResponse(title, url, TvType.TvSeries, emptyList()) {
                plot = description
                posterUrl = poster
            }
            else -> newMovieLoadResponse(title, url, type, url) {
                plot = description
                posterUrl = poster
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Let Tapmad's official player enforce its free/subscription access rules.
        return false
    }
}
