package com.example.hindidrama

import android.util.Base64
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
        "$mainUrl/" to "Latest Dramas",
        "$mainUrl/category/korean/" to "Korean Dramas",
        "$mainUrl/category/chinese/" to "Chinese Dramas",
        "$mainUrl/category/japanese/" to "Japanese Dramas",
        "$mainUrl/category/indian/" to "Indian Dramas"
    )

    private fun resolveUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.replace("\\/", "/")?.trim('"', '\'', '\\', '(', ')') ?: return null
        if (trimmed.isEmpty() || trimmed.startsWith("about:") || trimmed.startsWith("javascript:")) return null
        return when {
            trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "${mainUrl.trimEnd('/')}$trimmed"
            else -> "${mainUrl.trimEnd('/')}/$trimmed"
        }
    }

    private fun decodeBase64Candidates(text: String): List<String> {
        val decodedList = mutableListOf<String>()
        Regex("""[A-Za-z0-9+/=]{24,}""").findAll(text).take(80).forEach { match ->
            try {
                val bytes = Base64.decode(match.value, Base64.DEFAULT)
                val decoded = String(bytes, StandardCharsets.UTF_8)
                if (decoded.contains("http", ignoreCase = true) ||
                    decoded.contains("luplaylu", ignoreCase = true) ||
                    decoded.contains("lulu", ignoreCase = true) ||
                    decoded.contains(".m3u8", ignoreCase = true)
                ) {
                    decodedList.add(decoded)
                }
            } catch (_: Exception) {
            }
        }
        return decodedList
    }

    private fun unpackEvalScripts(text: String): String {
        val packedRegex = Regex(
            """\}\s*\(\s*'(.*?)'\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*'(.*?)'\.split\s*\(\s*'\|'\s*\)""",
            setOf(RegexOption.DOT_MATCHES_ALL)
        )
        val unpackedParts = mutableListOf<String>()
        packedRegex.findAll(text).forEach { match ->
            val payload = match.groupValues[1]
            val radix = match.groupValues[2].toIntOrNull() ?: 36
            val count = match.groupValues[3].toIntOrNull() ?: 0
            val syms = match.groupValues[4].split("|")
            if (radix in 2..62 && count > 0) {
                var result = payload
                for (i in count - 1 downTo 0) {
                    val word = if (i < syms.size && syms[i].isNotEmpty()) syms[i] else i.toString(radix.coerceAtMost(36))
                    val token = i.toString(radix.coerceAtMost(36))
                    result = result.replace(Regex("""\b${Regex.escape(token)}\b"""), word)
                }
                unpackedParts.add(result)
            }
        }
        return unpackedParts.joinToString("\n")
    }

    private fun extractM3u8Urls(content: String): List<String> {
        val normalized = content.replace("\\/", "/")
        val regex = Regex("""https?://[^\s"'<>\\)]+(?:master\.m3u8|\.m3u8)[^\s"'<>\\)]*""", RegexOption.IGNORE_CASE)
        return regex.findAll(normalized)
            .map { it.value.trim().trimEnd(',', ';', ')', ']', '}') }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()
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
        val base = request.data.trimEnd('/')
        val targetUrl = if (page <= 1) "$base/" else "$base/page/$page/"
        val doc = try {
            app.get(targetUrl, headers = defaultHeaders).document
        } catch (_: Exception) {
            app.get(request.data, headers = defaultHeaders).document
        }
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
                    epText.contains("watch", ignoreCase = true) ||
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

    private fun collectCandidateUrls(doc: org.jsoup.nodes.Document, html: String): List<String> {
        val urls = mutableListOf<String>()

        doc.select("iframe, embed, source, video, a, button, li, div, span").forEach { el ->
            listOf(
                el.attr("src"),
                el.attr("data-src"),
                el.attr("data-url"),
                el.attr("data-embed"),
                el.attr("data-link"),
                el.attr("data-server"),
                el.attr("data-player"),
                el.attr("data-episode"),
                el.attr("data-id"),
                el.attr("data-post"),
                el.attr("href")
            ).forEach { raw ->
                val resolved = resolveUrl(raw)
                if (!resolved.isNullOrBlank()) {
                    urls.add(resolved)
                }
            }

            val onclickVal = el.attr("onclick")
            if (onclickVal.isNotBlank()) {
                Regex("""https?://[^\s"'<>()\\]+|/[^\s"'<>()\\]+""").findAll(onclickVal).forEach { m ->
                    resolveUrl(m.value)?.let { urls.add(it) }
                }
            }
        }

        val combined = buildString {
            append(html)
            append('\n')
            append(unpackEvalScripts(html))
            append('\n')
            decodeBase64Candidates(html).forEach {
                append(it)
                append('\n')
            }
        }.replace("\\/", "/")

        Regex("""https?://[^\s"'<>\\)]+(?:luplaylu|lulu|abyss|byse|vidara|vidhd)[^\s"'<>\\)]*""", RegexOption.IGNORE_CASE)
            .findAll(combined)
            .forEach { match ->
                resolveUrl(match.value)?.let { urls.add(it) }
            }

        extractM3u8Urls(combined).forEach { m3u8Url ->
            urls.add(m3u8Url)
        }

        return urls.distinct()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val res = app.get(data, headers = defaultHeaders)
        val doc = res.document
        val rawHtml = res.text

        val initialCandidates = collectCandidateUrls(doc, rawHtml)
        val extraPlayerPages = initialCandidates.filter { candidate ->
            !candidate.contains(".m3u8", ignoreCase = true) &&
                !candidate.contains("luplaylu", ignoreCase = true) &&
                (
                    candidate.contains("embed", ignoreCase = true) ||
                        candidate.contains("player", ignoreCase = true) ||
                        candidate.contains("server", ignoreCase = true) ||
                        candidate.contains("watch", ignoreCase = true) ||
                        candidate.contains("episode", ignoreCase = true)
                    )
        }.take(10)

        val allEmbeds = initialCandidates.toMutableList()
        for (subPageUrl in extraPlayerPages) {
            try {
                val subRes = app.get(subPageUrl, headers = defaultHeaders)
                allEmbeds.addAll(collectCandidateUrls(subRes.document, subRes.text))
            } catch (_: Exception) {
            }
        }

        var foundAny = false
        var serverIndex = 1

        for (embedUrl in allEmbeds.distinct()) {
            if (embedUrl.contains(".m3u8", ignoreCase = true)) {
                val label = "$name Server $serverIndex HLS"
                callback(
                    newExtractorLink(
                        source = name,
                        name = label,
                        url = embedUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = data
                        this.headers = mapOf(
                            "Referer" to data,
                            "Origin" to mainUrl
                        )
                        this.quality = Qualities.Unknown.value
                    }
                )
                serverIndex++
                foundAny = true
                continue
            }

            if (embedUrl.contains("luplaylu", ignoreCase = true) || embedUrl.contains("lulu", ignoreCase = true)) {
                val playerHeaders = mapOf(
                    "User-Agent" to defaultHeaders["User-Agent"]!!,
                    "Referer" to "$mainUrl/",
                    "Origin" to mainUrl
                )
                val playerHtml = try {
                    app.get(embedUrl, headers = playerHeaders).text
                } catch (_: Exception) {
                    ""
                }

                val decodedPlayer = buildString {
                    append(playerHtml)
                    append('\n')
                    append(unpackEvalScripts(playerHtml))
                    append('\n')
                    decodeBase64Candidates(playerHtml).forEach {
                        append(it)
                        append('\n')
                    }
                }
                val m3u8Urls = extractM3u8Urls(decodedPlayer)

                for (streamUrl in m3u8Urls) {
                    val label = "$name LuluStream Server $serverIndex"
                    callback(
                        newExtractorLink(
                            source = "$name LuluStream",
                            name = label,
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
                    serverIndex++
                    foundAny = true
                }
            }
        }

        return foundAny
    }
}
