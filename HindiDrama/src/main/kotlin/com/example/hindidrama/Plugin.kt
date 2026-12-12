package com.example.hindidrama

import android.content.Context
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class Plugin : BasePlugin() {
    override fun load(context: Context) {
        registerMainAPI(HindiDramaProvider())
    }
}
