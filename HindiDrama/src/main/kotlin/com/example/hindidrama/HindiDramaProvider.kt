package com.example.hindidrama

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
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
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries)

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl
    )

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Latest Dramas"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val targetUrl = if (page <= 1) request.data else "${request.data.trimEnd('/')}/page/$page/"
        val doc = app.get(targetUrl, headers = defaultHeaders).document
        val items = doc.select("article, .post, .item, .movie-item, .drama-item").mapNotNull { el ->
            val linkEl = el.selectFirst("a[href]") ?: return@mapNotNull null
            val href = fixUrlNull(linkEl.attr("href")) ?: return@mapNotNull null
            val title = el.selectFirst("h2, h3, .title, .entry-title")?.text()?.trim()
                ?: linkEl.attr("title").ifBlank { linkEl.text() }.trim()
            if (title.isBlank()) return@mapNotNull null
            val poster = el.selectFirst("img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("src") }
            }?.let { fixUrlNull(it) }

            newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
                posterUrl = poster
            }
        }
        return newHomePageResponse(HomePageList(request.name, items), hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.toString())
        val searchUrl = "$mainUrl/?s=$encoded"
        val doc = app.get(searchUrl, headers = defaultHeaders).document
        return doc.select("article, .post, .item, .search-item, .result-item").mapNotNull { el ->
            val linkEl = el.selectFirst("a[href]") ?: return@mapNotNull null
            val href = fixUrlNull(linkEl.attr("href")) ?: return@mapNotNull null
            val title = el.selectFirst("h2, h3, .title, .entry-title")?.text()?.trim()
                ?: linkEl.attr("title").ifBlank { linkEl.text() }.trim()
            if (title.isBlank()) return@mapNotNull null
            val poster = el.selectFirst("img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("src") }
            }?.let { fixUrlNull(it) }

            newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
                posterUrl = poster
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = defaultHeaders).document
        val title = doc.selectFirst("h1, .entry-title, .post-title")?.text()?.trim() ?: "HindiDrama"
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.let { fixUrlNull(it) }
            ?: doc.selectFirst(".poster img, .thumb img, article img")?.attr("src")?.let { fixUrlNull(it) }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
            ?: doc.selectFirst(".entry-content p, .description p, .synopsis")?.text()?.trim()

        val episodeLinks = doc.select("a[href]").mapNotNull { a ->
            val epUrl = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            val epText = a.text().trim()
            if (epUrl != url && (epText.contains("episode", ignoreCase = true) || epText.contains("ep", ignoreCase = true) || epUrl.contains("episode", ignoreCase = true))) {
                newEpisode(epUrl) {
                    name = epText.ifBlank { "Episode" }
                }
            } else {
                null
            }
        }.distinctBy { it.data }

        val episodes = episodeLinks.ifEmpty {
            listOf(newEpisode(url) { name = "Watch" })
        }

        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            posterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (com.lagradost.cloudstream3.SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = defaultHeaders).document
        val embedUrls = mutableListOf<String>()

        doc.select("iframe[src], source[src], video[src]").forEach { el ->
            val rawSrc = el.attr("src").ifBlank { el.attr("data-src") }
            val resolved = fixUrlNull(rawSrc)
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
