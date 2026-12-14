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
import com.lagradost.cloudstream3.utils.loadExtractor
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class HindiDramaProvider : MainAPI() {
    override var mainUrl = "https://hindidrama.net"
    override var name = "HindiDrama"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl
    )

    private val luluHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36",
        "Accept" to "*/*",
        "Referer" to "https://luplaylu.com/",
        "Origin" to "https://luplaylu.com"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Latest Dramas",
        "$mainUrl/korean" to "Korean Dramas",
        "$mainUrl/chinese" to "Chinese Dramas",
        "$mainUrl/japanese" to "Japanese Dramas",
        "$mainUrl/indian" to "Indian Dramas",
        "$mainUrl/trending" to "Trending Dramas"
    )

    private fun resolveUrl(raw: String?, base: String = mainUrl): String? {
        val trimmed = raw?.trim()?.replace("\\/", "/")?.trim('"', '\'', '\\', '(', ')') ?: return null
        if (trimmed.isEmpty() || trimmed.startsWith("about:") || trimmed.startsWith("javascript:")) return null
        return try {
            // Resolve against the actual page URL, not just the site origin.
            // Episode pages link to root-relative routes such as /download/tvshow_srv;
            // concatenating those onto the episode path produces an invalid URL.
            java.net.URI(base).resolve(java.net.URI(trimmed)).toString()
        } catch (_: Exception) {
            try {
                java.net.URL(java.net.URL(base), trimmed).toString()
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun decodeBase64Candidates(text: String): List<String> {
        val decodedList = mutableListOf<String>()
        Regex("""[A-Za-z0-9+/=_-]{20,}""").findAll(text).take(150).forEach { match ->
            try {
                val normalized = match.value.replace('-', '+').replace('_', '/')
                val padLen = (4 - normalized.length % 4) % 4
                val padded = normalized + "=".repeat(padLen)
                val bytes = Base64.decode(padded, Base64.DEFAULT)
                val decoded = String(bytes, StandardCharsets.UTF_8)
                if (decoded.contains("http", ignoreCase = true) ||
                    decoded.contains("luplaylu", ignoreCase = true) ||
                    decoded.contains("lulu", ignoreCase = true) ||
                    decoded.contains("hls", ignoreCase = true) ||
                    decoded.contains("tnmr", ignoreCase = true) ||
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

    private fun extractM3u8AndHlsUrls(content: String, base: String = mainUrl): List<String> {
        val normalized = content.replace("\\/", "/")
        val results = mutableListOf<String>()

        Regex("""https?://[^\s"'<>\\)]+(?:master\.m3u8|\.m3u8)[^\s"'<>\\)]*""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .forEach { m ->
                resolveUrl(m.value.trimEnd(',', ';', ')', ']', '}'), base)?.let { results.add(it) }
            }

        Regex("""(?:file|src|url|hls|stream|playlist|master)\s*[:=]\s*["']([^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .forEach { m ->
                resolveUrl(m.groupValues[1], base)?.let { results.add(it) }
            }

        // Player configs often store relative playlist paths rather than absolute URLs.
        Regex("""["']((?:https?:)?//[^"'<>]+\.m3u8[^"'<>]*|/[^"'<>]+\.m3u8[^"'<>]*|(?:\.\.?/)?[^"'<>]+\.m3u8[^"'<>]*)["']""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .forEach { m ->
                resolveUrl(m.groupValues[1], base)?.let { results.add(it) }
            }

        Regex("""https?://[^\s"'<>\\)]+/hls\d*/[^\s"'<>\\)]+""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .forEach { m ->
                val rawUrl = m.value.trim().trimEnd(',', ';', ')', ']', '}')
                val queryPart = rawUrl.substringAfter('?', "").takeIf { it.isNotBlank() }?.let { "?$it" } ?: ""
                val withoutQuery = rawUrl.substringBefore('?')
                if (withoutQuery.endsWith(".m3u8", ignoreCase = true)) {
                    resolveUrl(rawUrl, base)?.let { results.add(it) }
                } else {
                    val dirPart = if (withoutQuery.contains("/seg-", ignoreCase = true) || withoutQuery.contains('.')) {
                        withoutQuery.substringBeforeLast('/')
                    } else {
                        withoutQuery.trimEnd('/')
                    }
                    resolveUrl("$dirPart/master.m3u8$queryPart", base)?.let { results.add(it) }
                    resolveUrl("$dirPart/index.m3u8$queryPart", base)?.let { results.add(it) }
                }
            }

        return results.distinct()
    }

    private fun extractVttSubtitles(content: String, base: String = mainUrl): List<String> {
        val normalized = content.replace("\\/", "/")
        return Regex("""https?://[^\s"'<>\\)]+\.vtt[^\s"'<>\\)]*""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .mapNotNull { resolveUrl(it.value.trimEnd(',', ';', ')', ']', '}'), base) }
            .distinct()
            .toList()
    }

    private fun isDramaDetailUrl(url: String): Boolean {
        val path = url.removePrefix(mainUrl).substringBefore('?').trimEnd('/')
        return path.startsWith("/hindi-dubbed-online/")
    }

    private fun extractSearchItems(doc: org.jsoup.nodes.Document, queryFilter: String? = null): List<SearchResponse> {
        val query = queryFilter?.trim()?.lowercase().orEmpty()
        val seen = linkedSetOf<String>()
        val results = mutableListOf<SearchResponse>()

        // HindiDrama's current pages use /hindi-dubbed-online/<slug> for drama detail pages.
        // Do not use broad ".box" selectors: on the homepage those can match the Top 10
        // widget and hide the Latest Added section.
        doc.select("a[href]").forEach { link ->
            val href = resolveUrl(link.attr("href")) ?: return@forEach
            if (!isDramaDetailUrl(href)) return@forEach
            if (!seen.add(href.substringBefore('?').trimEnd('/'))) return@forEach

            var card: org.jsoup.nodes.Element? = link
            var poster: String? = null
            var title = ""
            repeat(7) {
                val current = card ?: return@repeat
                if (poster.isNullOrBlank()) {
                    val img = current.selectFirst("img")
                    val raw = img?.attr("data-src")?.takeIf { it.isNotBlank() }
                        ?: img?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
                        ?: img?.attr("src")?.takeIf { it.isNotBlank() }
                    poster = resolveUrl(raw)
                    if (title.isBlank()) title = img?.attr("alt")?.trim().orEmpty()
                }
                if (title.isBlank()) {
                    title = current.selectFirst("h3, h4, [class*=drama-title], [class*=movie-title]")
                        ?.text()?.trim().orEmpty()
                }
                card = current.parent()
            }

            if (title.isBlank()) title = link.attr("title").trim()
            if (title.isBlank()) title = link.text().trim()
            if (title.isBlank() || title.length < 2) {
                title = href.substringBefore('?').trimEnd('/').substringAfterLast('/')
                    .replace('-', ' ').replace(Regex("\\bs0?1\\b"), "")
                    .replace(Regex("\\s+"), " ").trim()
            }
            // Avoid adding navigation, category labels or generic links.
            if (title.length < 2 || title.equals("Home", true) || title.equals("All Drama", true)) return@forEach
            if (query.isNotEmpty() && !title.lowercase().contains(query)) return@forEach

            results.add(newTvSeriesSearchResponse(title, href, TvType.AsianDrama) {
                posterUrl = poster
            })
        }

        return results
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data.trimEnd('/')
        val targetUrl = if (page <= 1) "$base/" else "$base/page/$page/"
        val doc = app.get(targetUrl, headers = defaultHeaders).document
        val items = extractSearchItems(doc)
        return newHomePageResponse(HomePageList(request.name, items), hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.toString())
        val searchUrls = listOf(
            "$mainUrl/?s=$encoded",
            "$mainUrl/?q=$encoded",
            "$mainUrl/search/?q=$encoded",
            "$mainUrl/search/$encoded/"
        ).distinct()

        for (searchUrl in searchUrls) {
            try {
                val doc = app.get(searchUrl, headers = defaultHeaders).document
                val items = extractSearchItems(doc, query)
                if (items.isNotEmpty()) return items
            } catch (_: Exception) {
                // Try the next common search route.
            }
        }
        return emptyList()
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = defaultHeaders).document
        val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.ifBlank { null }
            ?: "HindiDrama"
        val ogImage = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val fallbackImg = doc.selectFirst("img[alt], img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }
        val poster = resolveUrl(ogImage?.takeIf { it.isNotBlank() } ?: fallbackImg)
        val ogDesc = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
        val fallbackDesc = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?: doc.selectFirst("main p, article p, p")?.text()?.trim()
        val plot = ogDesc?.takeIf { it.isNotBlank() } ?: fallbackDesc

        // Current site episode pages use /hindi-dubbed/<episode-slug>; the drama page
        // lists every episode as a link, not necessarily as an anchor containing "episode".
        val episodeLinks = doc.select("a[href]").mapNotNull { a ->
            val epUrl = resolveUrl(a.attr("href")) ?: return@mapNotNull null
            val path = epUrl.removePrefix(mainUrl).substringBefore('?')
            if (!path.startsWith("/hindi-dubbed/") || epUrl.trimEnd('/') == url.trimEnd('/')) {
                return@mapNotNull null
            }
            val epText = a.text().trim()
            val slugEpisode = Regex("""(?i)(?:-e|episode-?)(\d+)""").find(path)?.groupValues?.getOrNull(1)
            val episodeName = epText.takeIf { it.isNotBlank() }
                ?: slugEpisode?.let { "Episode $it" } ?: "Episode"
            newEpisode(epUrl).apply { name = episodeName }
        }.distinctBy { it.data }

        val episodes = episodeLinks.ifEmpty {
            listOf(newEpisode(url).apply { name = "Watch" })
        }
        return newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
            posterUrl = poster
            this.plot = plot
        }
    }

    private fun collectCandidateUrls(doc: org.jsoup.nodes.Document, html: String, base: String = mainUrl): List<String> {
        val urls = mutableListOf<String>()

        doc.select("*").forEach { el ->
            el.attributes().forEach { attr ->
                val attrName = attr.key.lowercase()
                val attrVal = attr.value
                if (attrName == "src" || attrName == "href" || attrName.startsWith("data-")) {
                    resolveUrl(attrVal, base)?.let { urls.add(it) }
                }
            }

            val onclickVal = el.attr("onclick")
            if (onclickVal.isNotBlank()) {
                Regex("""https?://[^\s"'<>()\\]+|/[^\s"'<>()\\]+""").findAll(onclickVal).forEach { m ->
                    resolveUrl(m.value, base)?.let { urls.add(it) }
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

        Regex("""https?://[^\s"'<>\\)]+(?:luplaylu|lulu|abyss|byse|vidara|vidhd|tnmr\.org|sssrr\.org)[^\s"'<>\\)]*""", RegexOption.IGNORE_CASE)
            .findAll(combined)
            .forEach { match ->
                resolveUrl(match.value, base)?.let { urls.add(it) }
            }

        Regex("""/(?:e|embed|v|watch|play)/[A-Za-z0-9_-]{4,}[^\s"'<>\\)]*""").findAll(combined).forEach { m ->
            resolveUrl(m.value, "https://luplaylu.com")?.let { urls.add(it) }
        }

        extractM3u8AndHlsUrls(combined, base).forEach { streamUrl ->
            urls.add(streamUrl)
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

        val initialCandidates = (collectCandidateUrls(doc, rawHtml, data) +
            doc.select("iframe[src], video[src], source[src]").mapNotNull {
                resolveUrl(it.attr("src"), data)
            }).distinct()
        // Turbo/hidden-browser logs show that HindiDrama's JavaScript player
        // creates this frame dynamically. Static HTTP parsing does not see it,
        // so construct the same tvshow_srv frame URL from the episode slug.
        val episodeSlug = data.substringBefore('?').trimEnd('/').substringAfterLast('/')
        val turboPlayerFrame = "$mainUrl/embed/tvshow_srv?search=${URLEncoder.encode(episodeSlug, StandardCharsets.UTF_8.toString())}"

        // Fetch iframe pages even when their URL has no obvious "player/embed" keyword.
        val iframePages = doc.select("iframe[src], iframe[data-src]").mapNotNull { frame ->
            resolveUrl(frame.attr("data-src").ifBlank { frame.attr("src") }, data)
        }
        val playerFramePages = (listOf(turboPlayerFrame) + iframePages).distinct()
        val keywordPlayerPages = initialCandidates.filter { candidate ->
            !candidate.contains(".m3u8", ignoreCase = true) &&
                !candidate.contains("/hls", ignoreCase = true) &&
                !candidate.contains("tnmr.org", ignoreCase = true) &&
                !candidate.contains("luplaylu", ignoreCase = true) &&
                !candidate.contains("lulu", ignoreCase = true) &&
                (
                    candidate.contains("embed", ignoreCase = true) ||
                        candidate.contains("player", ignoreCase = true) ||
                        candidate.contains("server", ignoreCase = true) ||
                        candidate.contains("ajax", ignoreCase = true)
                    )
        }
        // Avoid fetching ordinary episode/watch navigation URLs as iframes. Those
        // sequential requests were adding 10-30 seconds without finding streams.
        val extraPlayerPages = (playerFramePages + keywordPlayerPages).distinct().take(6)

        // HindiDrama keeps the actual alternative host links on a separate
        // /download/tvshow_srv page. Follow that page before trying extractors.
        val downloadServerPages = doc.select("a[href]").mapNotNull { link ->
            val href = resolveUrl(link.attr("href"), data) ?: return@mapNotNull null
            if (href.contains("/download/tvshow_srv", ignoreCase = true) ||
                href.contains("tvshow_srv", ignoreCase = true)
            ) href else null
        }.distinct().take(4)

        val allEmbeds = (initialCandidates + playerFramePages).toMutableList()
        val embedReferers = linkedMapOf<String, String>()
        (initialCandidates + playerFramePages).forEach { embedReferers[it] = data }
        for (downloadPageUrl in downloadServerPages) {
            try {
                val downloadRes = app.get(
                    downloadPageUrl,
                    headers = defaultHeaders + mapOf("Referer" to data)
                )
                val downloadDoc = downloadRes.document
                // The download page exposes the real alternatives as separate anchors
                // (Main Download, Byse, LuluStream). Collect these explicitly first,
                // including lazy/data attributes used by some page variants.
                val serverEntries = downloadDoc.select("a[href], a[data-href], a[data-url], [onclick]").mapNotNull { entry ->
                    val raw = entry.attr("data-href").ifBlank {
                        entry.attr("data-url").ifBlank { entry.attr("href") }
                    }
                    resolveUrl(raw, downloadPageUrl)
                }
                allEmbeds.addAll(serverEntries)
                serverEntries.forEach { embedReferers[it] = downloadPageUrl }
                val pageCandidates = collectCandidateUrls(downloadDoc, downloadRes.text, downloadPageUrl)
                allEmbeds.addAll(pageCandidates)
                pageCandidates.forEach { embedReferers[it] = downloadPageUrl }
            } catch (_: Exception) {
                // Continue with iframe and other player candidates if the server list is unavailable.
            }
        }

        for (subPageUrl in extraPlayerPages) {
            try {
                val subRes = app.get(
                    subPageUrl,
                    headers = defaultHeaders + mapOf("Referer" to data)
                )
                val subDoc = subRes.document
                // Server selectors on tvshow_srv are not always anchors: some site
                // versions put the target in button/input/select data attributes.
                val serverControls = subDoc.select(
                    "a[href], button, input, option, [data-href], [data-url], [data-src], [data-link], [data-embed], [data-iframe], [onclick]"
                ).mapNotNull { control ->
                    val raw = sequenceOf(
                        control.attr("data-href"),
                        control.attr("data-url"),
                        control.attr("data-link"),
                        control.attr("data-embed"),
                        control.attr("data-iframe"),
                        control.attr("data-src"),
                        control.attr("href"),
                        control.attr("value"),
                        control.attr("src")
                    ).firstOrNull { value ->
                        value.isNotBlank() && (
                            value.startsWith("http", true) ||
                            value.startsWith("/") ||
                            value.contains(".php", true) ||
                            value.contains("/e/", true) ||
                            value.contains("/embed/", true)
                        )
                    }
                    resolveUrl(raw, subPageUrl)
                }
                allEmbeds.addAll(serverControls)
                serverControls.forEach { embedReferers[it] = subPageUrl }
                val pageCandidates = collectCandidateUrls(subDoc, subRes.text, subPageUrl)
                allEmbeds.addAll(pageCandidates)
                pageCandidates.forEach { embedReferers[it] = subPageUrl }
            } catch (_: Exception) {
            }
        }

        // Crawl one additional layer of discovered player pages. Several server
        // buttons lead to an intermediate embed page which then contains the real
        // iframe/player URL; delegating only the first page hides those alternatives.
        val alreadyFetchedPages = (extraPlayerPages + downloadServerPages).toMutableSet()
        val crawlSeeds = allEmbeds.distinct().filter { candidate ->
            val path = candidate.substringBefore('?').lowercase()
            val isMedia = path.endsWith(".m3u8") || path.endsWith(".mp4") ||
                path.endsWith(".mkv") || path.endsWith(".webm") ||
                path.endsWith(".mpd") || path.endsWith(".vtt") ||
                path.endsWith(".jpg") || path.endsWith(".png")
            val isPlayerPath = listOf("/e/", "/embed/", "/player/", "/watch/", "/video/", "/v/")
                .any { path.contains(it) }
            val isKnownPlayerHost = listOf(
                "byse", "lulu", "luplaylu", "vidhide", "vidhidepro", "filemoon",
                "dood", "voe", "streamtape", "mixdrop", "hydrax", "abyss",
                "morencius", "acek-cdn", "sssrr"
            ).any { candidate.contains(it, ignoreCase = true) }
            !isMedia && (isPlayerPath || isKnownPlayerHost)
        }.take(18)

        for (pageCandidate in crawlSeeds) {
            if (!alreadyFetchedPages.add(pageCandidate)) continue
            try {
                val parentReferer = embedReferers[pageCandidate] ?: data
                val pageRes = app.get(
                    pageCandidate,
                    headers = defaultHeaders + mapOf("Referer" to parentReferer)
                )
                val pageDoc = pageRes.document
                val nestedCandidates = collectCandidateUrls(pageDoc, pageRes.text, pageCandidate) +
                    pageDoc.select("iframe[src], iframe[data-src], video[src], source[src]").mapNotNull { frame ->
                        resolveUrl(frame.attr("data-src").ifBlank { frame.attr("src") }, pageCandidate)
                    }
                nestedCandidates.distinct().forEach { nested ->
                    if (nested !in allEmbeds) allEmbeds.add(nested)
                    embedReferers.putIfAbsent(nested, pageCandidate)
                }
            } catch (_: Exception) {
                // One unavailable server must not prevent discovery of the others.
            }
        }

        var foundAny = false
        var serverIndex = 1

        for (embedUrl in allEmbeds.distinct()) {
            // Lulu CDN playlists require the LuPlayLu player-page session; direct
            // playback returns 403. master.txt is not a playable HLS playlist.
            val pathOnly = embedUrl.substringBefore('?').lowercase()
            val isLuluCdnPlaylist = embedUrl.contains("tnmr.org", ignoreCase = true) &&
                (pathOnly.endsWith(".m3u8") || pathOnly.contains("/hls"))
            val isTextMaster = pathOnly.endsWith("/master.txt") || pathOnly.endsWith(".txt")
            if (isLuluCdnPlaylist || isTextMaster) continue

            // Abyss/PlayHydrax returns direct Sora video URLs, not HLS.
            // Preserve the player-page Referer/Origin or sssrr.org may return Cloudflare 403.
            if (embedUrl.contains(".sssrr.org/sora/", ignoreCase = true)) {
                callback(
                    newExtractorLink(
                        source = "$name Abyss",
                        name = "$name Abyss Server $serverIndex",
                        url = embedUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "https://playhydrax.com/"
                        this.headers = mapOf(
                            "User-Agent" to defaultHeaders["User-Agent"].orEmpty(),
                            "Accept" to "*/*",
                            "Referer" to "https://playhydrax.com/",
                            "Origin" to "https://playhydrax.com"
                        )
                        this.quality = Qualities.Unknown.value
                    }
                )
                serverIndex++
                foundAny = true
                continue
            }

            if (embedUrl.contains(".m3u8", ignoreCase = true) || embedUrl.contains("/hls", ignoreCase = true)) {
                val host = try { java.net.URI(embedUrl).host?.removePrefix("www.") ?: "" } catch (_: Exception) { "" }
                val hostOrigin = if (host.isNotBlank()) "https://$host" else mainUrl
                val useLuluHeaders = embedUrl.contains("luplaylu", ignoreCase = true) || embedUrl.contains("lulu", ignoreCase = true)
                val useCdnOrigin = host.contains("morencius", true) || host.contains("acek-cdn", true)
                val refHeader = when {
                    useLuluHeaders -> "https://luplaylu.com/"
                    useCdnOrigin -> "$hostOrigin/"
                    else -> data
                }
                val origHeader = when {
                    useLuluHeaders -> "https://luplaylu.com"
                    useCdnOrigin -> hostOrigin
                    else -> mainUrl
                }
                val hostLabel = host.ifBlank { "HLS" }
                val label = "$name $hostLabel Server $serverIndex"

                callback(
                    newExtractorLink(
                        source = "$name $hostLabel",
                        name = label,
                        url = embedUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = refHeader
                        this.headers = mapOf(
                            "Referer" to refHeader,
                            "Origin" to origHeader
                        )
                        this.quality = Qualities.Unknown.value
                    }
                )
                serverIndex++
                foundAny = true
                continue
            }

            if (embedUrl.contains("luplaylu", ignoreCase = true) || embedUrl.contains("lulu", ignoreCase = true)) {
                val playerHtml = try {
                    app.get(embedUrl, headers = luluHeaders).text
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

                extractVttSubtitles(decodedPlayer, embedUrl).forEach { vttUrl ->
                    subtitleCallback(
                        SubtitleFile(
                            lang = "Subtitles",
                            url = vttUrl
                        )
                    )
                }

                // Keep the player page as the source of truth: Lulu's signed CDN
                // URL is rejected (403) when replayed outside its own player session.
                val streamUrls = extractM3u8AndHlsUrls(decodedPlayer, embedUrl)
                    .filterNot { it.contains("tnmr.org", ignoreCase = true) ||
                        it.substringBefore('?').endsWith(".txt", ignoreCase = true) }
                for (streamUrl in streamUrls) {
                    val label = "$name LuPlayLu Server $serverIndex"
                    callback(
                        newExtractorLink(
                            source = "$name LuPlayLu",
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

        // Delegate supported third-party embed pages to CloudStream's extractor registry.
        // The site's player may change domains; hard-coded host matching alone is brittle.
        // Delegate discovered nested embeds too; same-origin player routes may themselves
        // be supported by an extractor or expose another provider-specific player layer.
        // Try the site's explicit server buttons before generic player candidates.
        // This preserves the alternate Byse/Lulu routes instead of letting a single
        // VidHide HLS URL become the only visible source.
        val delegated = allEmbeds.distinct().sortedBy { candidate ->
            when {
                candidate.contains("byse", ignoreCase = true) -> 0
                candidate.contains("lulu", ignoreCase = true) || candidate.contains("luplaylu", ignoreCase = true) -> 1
                candidate.contains("filedot", ignoreCase = true) -> 2
                else -> 3
            }
        }
        for (candidate in delegated) {
            if (candidate == data) continue
            if (candidate.contains(".m3u8", ignoreCase = true) || candidate.contains(".vtt", ignoreCase = true)) continue
            try {
                val extracted = loadExtractor(candidate, embedReferers[candidate] ?: data, subtitleCallback, callback)
                foundAny = foundAny || extracted
            } catch (_: Exception) {
                // Unsupported embed: keep trying the remaining candidates.
            }
        }
        return foundAny
    }
}
