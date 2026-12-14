version = 28

android {
    namespace = "com.example.tapmad"
}

cloudstream {
    language = "ur"
    description = "Tapmad website categories: Home, Movies, Shows, Kids, Live TV and Sports. Parses visible categories and episode links without subscription-tier filtering. Uses an off-screen WebView to discover publicly requested media URLs; playback remains subject to Tapmad's official access controls."
    authors = listOf("rabeeltabassum-dotcom")
    status = 3
    tvTypes = listOf("Movie", "TvSeries", "Live")
    iconUrl = "https://www.tapmad.com/favicon.ico"
}
