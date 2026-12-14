package com.example.tapmad

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink

class TapmadProvider : MainAPI() {
    override var mainUrl = "https://www.tapmad.com"
    override var name = "Tapmad Free"
    override var lang = "ur"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.Live)

    private data class DirectoryItem(val title: String, val url: String, val description: String)

    // Directory entries only. Playback is intentionally not extracted or proxied.
    private val entries = listOf(
        DirectoryItem("Tapmad Movies", "$mainUrl/entertainment/movies", "Browse movies on Tapmad. Availability and free status are determined by Tapmad."),
        DirectoryItem("Tapmad Entertainment", "$mainUrl/entertainment", "Browse entertainment on Tapmad. Availability and free status are determined by Tapmad."),
        DirectoryItem("Tapmad Live TV", "$mainUrl/live-tv", "Browse live TV on Tapmad. Availability and free status are determined by Tapmad."),
        DirectoryItem("Tapmad Sports & Live Events", "$mainUrl/sports", "Browse live events on Tapmad. Availability and free status are determined by Tapmad.")
    )

    override val mainPage = mainPageOf(
        "$mainUrl/entertainment/movies" to "Movies",
        "$mainUrl/entertainment" to "Entertainment",
        "$mainUrl/live-tv" to "Live TV",
        "$mainUrl/sports" to "Live Events"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = entries.map { item ->
            newMovieSearchResponse(item.title, item.url, TvType.Movie) {
                posterUrl = "$mainUrl/favicon.ico"
            }
        }
        return newHomePageResponse(HomePageList("Official Tapmad sections", items), hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return entries.map { item ->
            newMovieSearchResponse(item.title, item.url, TvType.Movie)
        }
        return entries.filter { it.title.contains(query, ignoreCase = true) }.map { item ->
            newMovieSearchResponse(item.title, item.url, TvType.Movie)
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val item = entries.firstOrNull { it.url == url }
        val title = item?.title ?: "Open Tapmad"
        val description = item?.description
            ?: "Continue on the official Tapmad website. This directory does not provide in-app video playback."
        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            plot = description + "\n\nOpen this section on Tapmad to check which titles or events are marked free."
            posterUrl = "$mainUrl/favicon.ico"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = false
}
