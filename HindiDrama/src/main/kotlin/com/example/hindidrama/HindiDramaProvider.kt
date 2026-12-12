package com.example.hindidrama

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class HindiDramaProvider : MainAPI() {
    override var mainUrl = "https://hindidrama.net"
    override var name = "HindiDrama"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl
    )

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Latest Dramas"
    )

    private fun resolveUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "${mainUrl.trimEnd('/')}$trimmed"
            else -> "${mainUrl.trimEnd('/')}/$trimmed"
        }
    }

    private fun extractSearchItems(doc: org.jsoup.nodes.Document): List<SearchResponse> {
        val containers = doc.select("article, .post, .item, .movie-item, .drama-item, .search-item, .result-item, .box, .card, .thumb")
        val parsedCards = containers.mapNotNull { el ->
            val linkEl = el.selectFirst("a[href]") ?: return@mapNotNull null
            val href = resolveUrl(linkEl.attr("href")) ?: return@mapNotNull null
            if (href.trimEnd('/') == mainUrl.trimEnd('/')) return@mapNotNull null

            val headingText = el.selectFirst("h1, h2, h3, h4, .title, .entry-title, .name")?.text()?.trim().orEmpty()
            val title = headingText.ifEmpty {
                linkEl.attr("title").trim().ifEmpty { linkEl.text().trim() }
            }
            if (title.isBlank() || title.length < 2) return@mapNotNull null

            val imgEl = el.selectFirst("img")
            val rawPoster = imgEl?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: imgEl?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
                ?: imgEl?.attr("src")
            val poster = resolveUrl(rawPoster)

            newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
                posterUrl = poster
            }
        }.distinctBy { it.url }

        if (parsedCards.isNotEmpty()) return parsedCards

        val baseHost = mainUrl.removePrefix("https://").removePrefix("http://").substringBefore("/")
        return doc.select("a[href]").mapNotNull { a ->
            val href = resolveUrl(a.attr("href")) ?: return@mapNotNull null
            if (!href.contains(baseHost, ignoreCase = true)) return@mapNotNull null
            if (href.contains("/category/") || href.contains("/tag/") || href.contains("/page/") || href.contains("/wp-")) {
                return@mapNotNull null
            }
            val title = a.attr("title").trim().ifEmpty { a.text().trim() }
            if (title.isBlank() || title.length < 3) return@mapNotNull null

            val imgEl = a.selectFirst("img")
            val rawPoster = imgEl?.attr("data-src")?.takeIf { it.isNotBlank() } ?: imgEl?.attr("src")
            val poster = resolveUrl(rawPoster)

            newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
                posterUrl = poster
            }
        }.distinctBy { it.url }.take(40)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val targetUrl = if (page <= 1) request.data else "${request.data.trimEnd('/')}/page/$page/"
        val doc = app.get(targetUrl, headers = defaultHeaders).document
        val items = extractSearchItems(doc)
        return newHomePageResponse(HomePageList(request.name, items), hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.toString())
        val searchUrl = "$mainUrl/?s=$encoded"
        val doc = app.get(searchUrl, headers = defaultHeaders).document
        return extractSearchItems(doc)
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = defaultHeaders).document
        val title = doc.selectFirst("h1, .entry-title, .post-title")?.text()?.trim()?.ifBlank { null } ?: "HindiDrama"
        val ogImage = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val fallbackImg = doc.selectFirst(".poster img, .thumb img, article img, img")?.attr("src")
        val poster = resolveUrl(ogImage?.takeIf { it.isNotBlank() } ?: fallbackImg)

        val ogDesc = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
        val fallbackDesc = doc.selectFirst(".entry-content p, .description p, .synopsis, p")?.text()?.trim()
        val plot = ogDesc?.takeIf { it.isNotBlank() } ?: fallbackDesc

        val episodeLinks = doc.select("a[href]").mapNotNull { a ->
            val epUrl = resolveUrl(a.attr("href")) ?: return@mapNotNull null
            val epText = a.text().trim()
            val isEpisode = epUrl != url && (
                epText.contains("episode", ignoreCase = true) ||
                    epText.contains("ep", ignoreCase = true) ||
                    epUrl.contains("episode", ignoreCase = true) ||
                    epUrl.contains("ep-", ignoreCase = true)
                )
            if (isEpisode) {
                newEpisode(epUrl).apply {
                    name = epText.ifBlank { "Episode" }
                }
            } else {
                null
            }
        }.distinctBy { it.data }

        val episodes = episodeLinks.ifEmpty {
            listOf(newEpisode(url).apply { name = "Watch" })
        }

        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            posterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = defaultHeaders).document
        val embedUrls = mutableListOf<String>()

        doc.select("iframe[src], iframe[data-src], source[src], video[src]").forEach { el ->
            val rawSrc = el.attr("src").takeIf { it.isNotBlank() } ?: el.attr("data-src")
            val resolved = resolveUrl(rawSrc)
            if (!resolved.isNullOrBlank()) {
                embedUrls.add(resolved)
            }
        }

        val htmlText = doc.html()
        Regex("""https?://[^\s"'<>]+luplaylu\.com[^\s"'<>]*""").findAll(htmlText).forEach { match ->
            embedUrls.add(match.value)
        }
        Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""").findAll(htmlText).forEach { match ->
            embedUrls.add(match.value)
        }

        var foundAny = false
        for (embedUrl in embedUrls.distinct()) {
            if (embedUrl.contains(".m3u8", ignoreCase = true)) {
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name HLS",
                        url = embedUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = mapOf(
                            "Referer" to "$mainUrl/",
                            "Origin" to mainUrl
                        )
                        this.quality = Qualities.Unknown.value
                    }
                )
                foundAny = true
                continue
            }

            if (embedUrl.contains("luplaylu.com", ignoreCase = true)) {
                val playerHeaders = mapOf(
                    "User-Agent" to defaultHeaders["User-Agent"]!!,
                    "Referer" to "$mainUrl/",
                    "Origin" to mainUrl
                )
                val playerBody = app.get(embedUrl, headers = playerHeaders).text
                val m3u8Urls = Regex("""https?://[^\s"'<>]+master\.m3u8[^\s"'<>]*|https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""")
                    .findAll(playerBody)
                    .map { it.value.replace("\\/", "/") }
                    .distinct()
                    .toList()

                for (streamUrl in m3u8Urls) {
                    callback(
                        newExtractorLink(
                            source = "$name LuPlayLu",
                            name = "$name LuPlayLu HLS",
                            url = streamUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = "https://luplaylu.com/"
                            this.headers = mapOf(
                                "Referer" to "https://luplaylu.com/",
                                "Origin" to "https://luplaylu.com"
                            )
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    foundAny = true
                }
            }
        }

        return foundAny
    }
}
