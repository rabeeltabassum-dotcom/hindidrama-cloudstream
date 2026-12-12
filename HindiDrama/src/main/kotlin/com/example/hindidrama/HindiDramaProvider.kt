package com.example.hindidrama

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

class HindiDramaProvider : MainAPI() {
    override var mainUrl = "https://hindidrama.net"
    override var name = "HindiDrama"
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries)
    override var lang = "hi"
    override val hasMainPage = true

    private val embedReferer = "https://luplaylu.com/"

    override val mainPage = mainPageOf(
        "$mainUrl/hindi-dubbed" to "Hindi Dubbed"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get(request.data, referer = "$mainUrl/").document
        val items = doc.select("a[href*='/watch-'], article a, .post a")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }

        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = app.get("$mainUrl/?s=${query.encode()}", referer = "$mainUrl/").document
        return doc.select("a[href*='/watch-'], article a, .post a")
            .mapNotNull { it.toSearchResult() }
            .filter { it.name.contains(query, ignoreCase = true) }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, referer = "$mainUrl/").document
        val title = doc.selectFirst("h1, .entry-title")?.text()?.trim() ?: "Hindi Drama"
        val poster = doc.selectFirst("meta[property='og:image']")?.attr("content")
        val plot = doc.selectFirst("meta[name='description']")?.attr("content")

        val episodeEls = doc.select("a[href*='episode'], a[href*='-e0'], a[href*='-ep-']")
            .filter { fixUrl(it.attr("href")) != url }
            .distinctBy { fixUrl(it.attr("href")) }

        val episodes = if (episodeEls.isNotEmpty()) {
            episodeEls.mapIndexed { idx, el ->
                newEpisode(fixUrl(el.attr("href"))) {
                    name = el.text().trim().ifEmpty { "Episode ${idx + 1}" }
                    episode = idx + 1
                }
            }
        } else {
            listOf(
                newEpisode(url) {
                    name = title
                    episode = 1
                }
            )
        }

        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageDoc = app.get(data, referer = "$mainUrl/").document
        var foundAny = false

        val embedUrls = pageDoc.select("iframe[src], iframe[data-src]")
            .mapNotNull { el ->
                val rawSrc = el.attr("src").ifBlank { el.attr("data-src") }
                fixUrlNull(rawSrc)
            }
            .filter { it.isNotBlank() && !it.contains("google") && !it.contains("doubleclick") }
            .distinct()

        for (embedUrl in embedUrls) {
            if (loadExtractor(embedUrl, data, subtitleCallback, callback)) {
                foundAny = true
            }

            val embedHtml = app.get(embedUrl, referer = "$mainUrl/").text
            val m3u8Regex = Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""")
            val matches = m3u8Regex.findAll(embedHtml)
                .map { it.value.replace("\\/", "/").replace("\\u0026", "&") }
                .distinct()

            for (m3u8Url in matches) {
                val activeReferer = if (embedUrl.contains("luplaylu")) embedReferer else embedUrl
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "HindiDrama HLS",
                        url = m3u8Url,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = activeReferer
                        this.headers = mapOf(
                            "Referer" to activeReferer,
                            "Origin" to activeReferer.removeSuffix("/")
                        )
                        this.quality = Qualities.Unknown.value
                    }
                )
                foundAny = true
            }
        }

        return foundAny
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val href = fixUrl(this.attr("href"))
        if (!href.startsWith(mainUrl) || href == mainUrl) return null

        val rawTitle = this.attr("title")
            .ifBlank { this.selectFirst("h2, h3, .title, img")?.attr("alt") ?: this.text() }
            .trim()
        if (rawTitle.isBlank()) return null

        val poster = this.selectFirst("img")?.let { img ->
            img.attr("src").ifBlank { img.attr("data-src") }
        }

        return newTvSeriesSearchResponse(rawTitle, href, TvType.AsianDrama) {
            this.posterUrl = fixUrlNull(poster)
        }
    }
}
