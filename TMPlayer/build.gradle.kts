dependencies {
    testImplementation("io.nayuki:qrcodegen:1.8.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation(kotlin("test"))
}

version = 5

cloudstream {
    description = "Stream videos directly from your Telegram chats & channels (inspired by TMPlayer) with TMDB HD posters, backdrops, cast, ratings & trailers. Log in via QR code or phone in Settings and pick chats for Home catalog rows."
    authors = listOf("lelouchcodes11")

    /**
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta-only
     */
    status = 1

    tvTypes = listOf("Movie", "TvSeries", "Anime", "Others")

    requiresResources = false
    language = "en"

    iconUrl = "https://raw.githubusercontent.com/dracu-lah/TMPlayer/main/fastlane/metadata/android/en-US/images/icon.png"
}

android {
    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        val tgApiId = (rootProject.extra["tgApiId"] as? Int) ?: 0
        val tgApiHash = ((rootProject.extra["tgApiHash"] as? String) ?: "").trim()
        val tmdbApiKey = ((rootProject.extra["tmdbApiKey"] as? String) ?: "").trim()
        // Lightweight compile-time XOR obfuscation so automated scanners / plain `strings`
        // cannot trivially scrape the app credentials from classes.dex.
        val mask = 0x5A
        fun xorHex(value: String, seed: Int): String = value.toByteArray(Charsets.UTF_8)
            .mapIndexed { idx, b ->
                val v = (b.toInt() and 0xff) xor ((seed + idx * 17) and 0xff)
                "%02x".format(v)
            }
            .joinToString("")
        val obfuscatedId = if (tgApiId > 0) (tgApiId xor 0x3C5A791B) else 0
        buildConfigField("int", "TG_API_ID_OBF", obfuscatedId.toString())
        buildConfigField("String", "TG_API_HASH_OBF", "\"${xorHex(tgApiHash, mask)}\"")
        buildConfigField("String", "TMDB_API_KEY_OBF", "\"${xorHex(tmdbApiKey, 0x6D)}\"")
    }
}
