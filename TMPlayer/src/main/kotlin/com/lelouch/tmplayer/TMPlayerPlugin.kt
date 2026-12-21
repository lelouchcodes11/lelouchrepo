package com.lelouch.tmplayer

import android.content.Context
import android.widget.Toast
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class TMPlayerPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(TMPlayerProvider(context.applicationContext))

        openSettings = { settingsContext ->
            try {
                TMPlayerSettingsDialog.show(settingsContext)
            } catch (t: Throwable) {
                runCatching {
                    Toast.makeText(
                        settingsContext,
                        "TMPlayer Settings error: ${t.javaClass.simpleName}: ${t.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }
}

