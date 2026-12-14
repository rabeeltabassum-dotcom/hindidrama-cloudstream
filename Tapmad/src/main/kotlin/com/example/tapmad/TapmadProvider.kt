package com.example.tapmad

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Element
import java.net.URI

/**
 * Tapmad public-page catalog adapter.
 *
 * Reads only public category/detail HTML pages and only lists cards explicitly
 * marked as free. It does not call undocumented APIs, copy media URLs, or bypass
 * Tapmad's player/access controls.
 */
class TapmadProvider : MainAPI() {
    override var mainUrl = "https://www.tapmad.com"
    override var name = "Tapmad Free"
    override var lang = "ur"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)

    private data class Section(
        val title: String,
        val url: String,
        val type: TvType
    )

    private val sections = listOf(
        Section("Free Movies", "$mainUrl/entertainment/movies", TvType.Movie),
        Section("Free Entertainment", "$mainUrl/entertainment", TvType.TvSeries),
        Section("Free Live TV", "$mainUrl/live", TvType.Live),
        Section("Free Live Events", "$mainUrl/sports", TvType.Live)
    )

    private val requestHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$mainUrl/"
    )

    override val mainPage = mainPageOf(
        sections[0].url to sections[0].title,
        sections[1].url to sections[1].title,
        sections[2].url to sections[2].title,
        sections[3].url to sections[3].title
    )

    private fun absoluteUrl(raw: String, base: String): String? {
        if (raw.isBlank() || raw.startsWith("javascript:", true) || raw.startsWith("data:", true)) return null
        return try {
            URI(base).resolve(raw).toString().takeIf {
                it.startsWith("https://www.tapmad.com/") || it == "https://www.tapmad.com"
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun Element.localCardContext(): String {
        val parts = mutableListOf<String>()
        parts += text()
        listOf("class", "id", "aria-label", "data-plan", "data-access", "data-content-type", "title")
            .forEach { key -> parts += attr(key) }
        var node: Element? = this
        repeat(5) {
            val current = node ?: return@repeat
            val marker = (current.className() + " " + current.id()).lowercase()
            if (current.tagName() in setOf("article", "li") ||
                marker.contains("card") || marker.contains("item") ||
                marker.contains("tile") || marker.contains("channel")) {
                parts += current.text()
                listOf("aria-label", "data-plan", "data-access", "data-content-type", "title")
                    .forEach { key -> parts += current.attr(key) }
                return parts.joinToString(" ").lowercase()
            }
            node = current.parent()
        }
        return parts.joinToString(" ").lowercase()
    }

    private fun Element.isExplicitlyFreeCard(): Boolean {
        val paid = Regex("\\b(premium|subscribe|subscription|paid|locked|vip|rent|buy now|subscribe to unlock)\\b", RegexOption.IGNORE_CASE)
        val free = Regex("\\b(free|watch free|free to watch|free content|free episode|free live|live free|upcoming sports free)\\b", RegexOption.IGNORE_CASE)
        val local = localCardContext()
        if (paid.containsMatchIn(local)) return false
        if (free.containsMatchIn(local)) return true

        // The site often places the access label in a section heading beside
        // the cards, not inside each clickable card. Inspect nearby ancestors.
        var node: Element? = this
        repeat(8) {
            val current = node ?: return@repeat
            val headings = current.select("h1,h2,h3,h4,h5,h6,[role=heading]").eachText()
            val headingText = headings.joinToString(" ").lowercase()
            val labels = listOf("class", "id", "aria-label", "title", "data-plan", "data-access")
                .joinToString(" ") { key -> current.attr(key) }.lowercase()
            val context = "$headingText $labels"

            // If a wrapper contains both free and premium headings, it is too
            // broad to classify this card; continue towards a narrower parent.
            val hasFree = free.containsMatchIn(context)
            val hasPaid = paid.containsMatchIn(context)
            if (hasPaid && !hasFree) return false
            if (hasFree && !hasPaid) return true
            node = current.parent()
        }
        return false
    }

    private fun extractFreeCards(doc: org.jsoup.nodes.Document, pageUrl: String, type: TvType): List<SearchResponse> {
        val results = linkedMapOf<String, SearchResponse>()
        doc.select("a[href]").forEach { anchor ->
            val href = absoluteUrl(anchor.attr("href"), pageUrl) ?: return@forEach
            if (href == pageUrl || href.substringBefore('?').trimEnd('/') in sections.map { it.url.trimEnd('/') }) return@forEach

            val image = anchor.selectFirst("img")
            val title = sequenceOf(
                anchor.attr("title"),
                image?.attr("alt").orEmpty(),
                anchor.selectFirst("h1,h2,h3,h4,[class*=title]")?.text().orEmpty(),
                anchor.text()
            ).map { it.trim() }.firstOrNull { it.length >= 2 } ?: return@forEach

            if (!anchor.isExplicitlyFreeCard()) return@forEach
            val key = href.substringBefore('?').trimEnd('/')
            if (results.containsKey(key)) return@forEach

            results[key] = when (type) {
                TvType.Live -> newMovieSearchResponse(title, href, TvType.Live)
                TvType.TvSeries -> newTvSeriesSearchResponse(title, href, TvType.TvSeries)
                else -> newMovieSearchResponse(title, href, TvType.Movie)
            }.apply {
                posterUrl = image?.let {
                    sequenceOf(it.attr("data-src"), it.attr("data-lazy-src"), it.attr("src"))
                        .mapNotNull { raw -> absoluteUrl(raw, pageUrl) }.firstOrNull()
                }
            }
        }
        return results.values.toList()
    }

    private suspend fun fetchSection(section: Section): List<SearchResponse> {
        return try {
            val response = app.get(section.url, headers = requestHeaders)
            if (!response.isSuccessful) emptyList()
            else extractFreeCards(response.document, section.url, section.type)
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val selected = sections.firstOrNull { it.url == request.data }
        if (selected != null) {
            val items = fetchSection(selected)
            return newHomePageResponse(
                HomePageList(selected.title, items),
                hasNext = false
            )
        }

        val rows = sections.map { section ->
            HomePageList(section.title, fetchSection(section))
        }
        return newHomePageResponse(rows, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val term = query.trim()
        if (term.length < 2) return emptyList()

        val found = linkedMapOf<String, SearchResponse>()
        sections.forEach { section ->
            fetchSection(section).forEach { item ->
                if (item.name.contains(term, ignoreCase = true)) {
                    val key = item.url.substringBefore('?').trimEnd('/')
                    found[key] = item
                }
            }
        }
        return found.values.toList()
    }

    override suspend fun load(url: String): LoadResponse {
        val section = sections.firstOrNull { it.url == url }
        val page = try {
            app.get(url, headers = requestHeaders).document
        } catch (_: Exception) {
            null
        }
        val title = page?.selectFirst("meta[property=og:title]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: page?.title()?.takeIf { it.isNotBlank() }
            ?: section?.title
            ?: "Tapmad"
        val poster = page?.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
        val description = page?.selectFirst("meta[name=description]")?.attr("content").orEmpty()

        return when (section?.type) {
            TvType.TvSeries -> newTvSeriesLoadResponse(title, url, TvType.TvSeries, listOf()) {
                plot = description
                posterUrl = poster
            }
            else -> newMovieLoadResponse(title, url, section?.type ?: TvType.Movie, url) {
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
        // Tapmad's official player owns playback. No protected stream extraction
        // or undocumented player endpoint is used by this catalog-only provider.
        return false
    }
}
