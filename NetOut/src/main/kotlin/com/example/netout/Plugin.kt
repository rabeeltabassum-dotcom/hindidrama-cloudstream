package com.example.netout

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class Plugin : BasePlugin() {
    override fun load() {
        registerMainAPI(NetOutProvider())
    }
}
