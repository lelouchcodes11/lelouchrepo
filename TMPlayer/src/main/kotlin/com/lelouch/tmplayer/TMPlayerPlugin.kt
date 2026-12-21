package com.lelouch.tmplayer

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class TMPlayerPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(TMPlayerProvider(context.applicationContext))

        openSettings = { settingsContext ->
            TMPlayerSettingsDialog.show(settingsContext)
        }
    }
}
