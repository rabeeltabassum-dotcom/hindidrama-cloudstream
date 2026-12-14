package com.example.tapmad

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink

/**
 * Official-site directory for Tapmad sections.
 *
 * This provider deliberately does not scrape undocumented APIs or extract protected
 * media URLs. Tapmad decides which titles are free and handles playback on its site.
 */
class TapmadProvider : MainAPI() {
    override var mainUrl = "https://www.tapmad.com"
    override var name = "Tapmad Free"
    override var lang = "ur"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.Live)

    private data class Section(
        val title: String,
        val url: String,
        val keywords: List<String>,
        val description: String
    )

    private val sections = listOf(
        Section(
            "Tapmad Movies",
            "$mainUrl/entertainment/movies",
            listOf("movie", "movies", "film", "films"),
            "Official Tapmad movies page. Check the Free label on Tapmad; paid titles are not represented as free here."
        ),
        Section(
            "Tapmad Entertainment",
            "$mainUrl/entertainment",
            listOf("entertainment", "drama", "dramas", "show", "shows"),
            "Official Tapmad entertainment page. Free availability is determined by Tapmad."
        ),
        Section(
            "Tapmad Live TV",
            "$mainUrl/live-tv",
            listOf("live", "tv", "channel", "channels", "live tv"),
            "Official Tapmad live TV page. Check Tapmad for free channel availability."
        ),
        Section(
            "Tapmad Live Events",
            "$mainUrl/sports",
            listOf("sport", "sports", "event", "events", "live event"),
            "Official Tapmad sports and live events page. Paid events are not advertised as free."
        )
    )

    override val mainPage = mainPageOf(
        "$mainUrl/entertainment/movies" to "Movies",
        "$mainUrl/entertainment" to "Entertainment",
        "$mainUrl/live-tv" to "Live TV",
        "$mainUrl/sports" to "Live Events"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // Respect the selected homepage section instead of returning the same four
        // unrelated directory cards for every tab.
        val selected = sections.firstOrNull { it.url == request.data }
        val items = if (selected != null) {
            listOf(selected)
        } else {
            sections
        }.map { section ->
            newMovieSearchResponse(section.title, section.url, TvType.Movie) {
                posterUrl = "$mainUrl/favicon.ico"
            }
        }

        return newHomePageResponse(
            HomePageList(request.name.ifBlank { "Official Tapmad sections" }, items),
            hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val normalized = query.trim().lowercase()
        if (normalized.isBlank()) return emptyList()

        // This is a section finder, not a fake title search. Do not return a
        // category for arbitrary movie/show names.
        return sections.filter { section ->
            section.keywords.any { keyword ->
                keyword == normalized || keyword.contains(normalized) || normalized.contains(keyword)
            }
        }.map { section ->
            newMovieSearchResponse(section.title, section.url, TvType.Movie) {
                posterUrl = "$mainUrl/favicon.ico"
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val section = sections.firstOrNull { it.url == url }
        val title = section?.title ?: "Open Tapmad"
        val description = section?.description
            ?: "Official Tapmad page. Check the site for free availability."

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            plot = "$description\n\nTapmad opens and controls its own playback. This plugin does not list paid titles as free or provide third-party stream links."
            posterUrl = "$mainUrl/favicon.ico"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Tapmad playback must use its official player / approved integration.
        // No undocumented endpoint, DRM bypass, or third-party playlist is used.
        return false
    }
}
