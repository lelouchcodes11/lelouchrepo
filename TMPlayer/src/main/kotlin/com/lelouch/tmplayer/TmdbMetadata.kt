package com.lelouch.tmplayer

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal data class ParsedMediaTitle(
    val cleanTitle: String,
    val year: Int? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val isTv: Boolean = false,
) {
    val cacheKey: String
        get() = "${cleanTitle.lowercase(Locale.ROOT)}|${year ?: 0}|${if (isTv) "tv" else "m"}"
}

internal data class TmdbCardMatch(
    val id: Int,
    val isTv: Boolean,
    val title: String,
    val year: Int?,
    val posterUrl: String?,
    val backdropUrl: String?,
    val voteAverage: Double?,
    val overview: String?,
    val imdbId: String? = null,
)

internal data class TmdbCastMember(
    val name: String,
    val character: String?,
    val profileUrl: String?,
)

internal data class TmdbFullDetails(
    val id: Int,
    val isTv: Boolean,
    val title: String,
    val year: Int?,
    val overview: String?,
    val posterUrl: String?,
    val backdropUrl: String?,
    val voteAverage: Double?,
    val runtimeMinutes: Int?,
    val genres: List<String>,
    val cast: List<TmdbCastMember>,
    val trailerUrl: String?,
    val imdbId: String?,
    val episodeName: String? = null,
    val episodeOverview: String? = null,
    val episodeStillUrl: String? = null,
)

/**
 * Parses noisy Telegram video filenames & captions into clean TMDB/Cinemeta search queries,
 * extracting movie/series title, release year, and TV season/episode numbers.
 */
internal object MediaTitleParser {
    private val EXT_REGEX = Regex("\\.(mp4|mkv|avi|mov|webm|m4v|ts|m2ts|flv|wmv|3gp)$", RegexOption.IGNORE_CASE)
    private val URL_OR_HANDLE_REGEX = Regex("(https?://\\S+|t\\.me/\\S+|@[A-Za-z0-9_]{3,})", RegexOption.IGNORE_CASE)
    private val BRACKET_PROMO_REGEX = Regex("\\[[^\\]]{1,60}\\]")
    private val PAREN_YEAR_REGEX = Regex("\\((19\\d{2}|20\\d{2})\\)")
    private val BARE_YEAR_REGEX = Regex("\\b(19\\d{2}|20\\d{2})\\b")

    private val SE_REGEX = Regex("\\bS(\\d{1,2})\\s*[._-]?\\s*E(\\d{1,3})\\b", RegexOption.IGNORE_CASE)
    private val ALT_SE_REGEX = Regex("\\b(\\d{1,2})x(\\d{1,3})\\b", RegexOption.IGNORE_CASE)
    private val WORD_SE_REGEX = Regex("\\bSeason\\s*(\\d{1,2})\\s*[-._ ]*\\s*(?:Episode|Ep\\.?)\\s*(\\d{1,3})\\b", RegexOption.IGNORE_CASE)
    private val SEASON_ONLY_REGEX = Regex("\\b(?:S(\\d{1,2})|Season\\s*(\\d{1,2}))\\b", RegexOption.IGNORE_CASE)
    private val EP_ONLY_REGEX = Regex("\\b(?:E|Ep\\.?)\\s*(\\d{1,3})\\b", RegexOption.IGNORE_CASE)

    private val CUTOFF_REGEX = Regex(
        "\\b(" +
            "2160p|1440p|1080p|720p|576p|480p|360p|4k|uhd|fhd|hdrip|hdts|camrip|hdcam|tsrip|predvd|pre-dvd|dvdscr|dvdrip|brrip|bdrip|bluray|blu-ray|web-dl|webdl|webrip|web-rip|hdtv|remux|imax|uncut|unrated|extended|director'?s?\\s+cut|repack|proper|" +
            "x264|x265|h\\.?264|h\\.?265|hevc|av1|xvid|divx|10bit|8bit|hdr|hdr10|hdr10\\+|dv|dolby|atmos|ddp5\\.?1|dd5\\.?1|dd\\+|aac|ac3|eac3|dts|truehd|flac|mp3|" +
            "dual\\s*audio|multi\\s*audio|hindi|tamil|telugu|malayalam|kannada|english|eng|hin|tam|tel|kor|jap|jpn|esub|esubs|msub|msubs|hc|subbed|dubbed|" +
            "nf|amzn|dsnp|hmax|atvp|hulu|zee5|jio|hotstar|voot|sonyliv|mxplayer" +
            ")\\b",
        RegexOption.IGNORE_CASE,
    )

    private val GENERIC_FILE_REGEX = Regex("^(vid|video|mov|img|dsc|document|file|telegram)[-_ ]*\\d+$", RegexOption.IGNORE_CASE)

    fun parse(fileName: String, caption: String): ParsedMediaTitle {
        val cleanFile = stripBasicNoise(EXT_REGEX.replace(fileName.trim(), ""))
        val captionFirstLine = caption.lineSequence()
            .map { stripBasicNoise(it) }
            .firstOrNull { it.length >= 2 }
            .orEmpty()

        val source = when {
            cleanFile.length >= 2 && !GENERIC_FILE_REGEX.matches(cleanFile) -> cleanFile
            captionFirstLine.isNotBlank() -> captionFirstLine
            else -> cleanFile.ifBlank { captionFirstLine }
        }
        return parseRaw(source)
    }

    fun parseRaw(rawInput: String): ParsedMediaTitle {
        var work = stripBasicNoise(EXT_REGEX.replace(rawInput.trim(), ""))
        work = work.replace('.', ' ').replace('_', ' ').replace(Regex("\\s+"), " ").trim()

        var season: Int? = null
        var episode: Int? = null
        var cutIdx = work.length

        fun applyCut(idx: Int) {
            if (idx in 2 until cutIdx) cutIdx = idx
        }

        val seMatch = SE_REGEX.find(work) ?: WORD_SE_REGEX.find(work) ?: ALT_SE_REGEX.find(work)
        if (seMatch != null) {
            season = seMatch.groupValues[1].toIntOrNull()
            episode = seMatch.groupValues[2].toIntOrNull()
            applyCut(seMatch.range.first)
        } else {
            val sMatch = SEASON_ONLY_REGEX.find(work)
            val eMatch = EP_ONLY_REGEX.find(work)
            if (sMatch != null) {
                season = (sMatch.groupValues[1].ifBlank { sMatch.groupValues[2] }).toIntOrNull()
                applyCut(sMatch.range.first)
            }
            if (eMatch != null) {
                episode = eMatch.groupValues[1].toIntOrNull()
                applyCut(eMatch.range.first)
            }
        }

        var year: Int? = null
        val parenYear = PAREN_YEAR_REGEX.find(work)
        if (parenYear != null) {
            year = parenYear.groupValues[1].toIntOrNull()
            if (parenYear.range.first >= 2) applyCut(parenYear.range.first)
        } else {
            val years = BARE_YEAR_REGEX.findAll(work).toList()
            val candidate = years.lastOrNull { it.range.first >= 2 }
            if (candidate != null) {
                year = candidate.groupValues[1].toIntOrNull()
                applyCut(candidate.range.first)
            }
        }

        val cutoff = CUTOFF_REGEX.find(work)
        if (cutoff != null && cutoff.range.first >= 2) {
            applyCut(cutoff.range.first)
        }

        var title = work.substring(0, cutIdx)
            .replace(Regex("[()\\[\\]{}]+"), " ")
            .replace(Regex("\\s*[-:|/]+\\s*$"), "")
            .replace(Regex("^\\s*[-:|/]+\\s*"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (title.length < 2) {
            title = work.replace(Regex("[()\\[\\]{}]+"), " ").replace(Regex("\\s+"), " ").trim()
        }

        val isTv = season != null || episode != null
        return ParsedMediaTitle(
            cleanTitle = title,
            year = year,
            season = season,
            episode = episode,
            isTv = isTv,
        )
    }

    private fun stripBasicNoise(s: String): String {
        var out = URL_OR_HANDLE_REGEX.replace(s, " ")
        out = BRACKET_PROMO_REGEX.replace(out, " ")
        out = out.replace(Regex("[\\u2600-\\u27BF\\uD83C-\\uDBFF\\uDC00-\\uDFFF]+"), " ")
        return out.replace(Regex("\\s+"), " ").trim()
    }
}

/**
 * ISP-resilient (Jio-safe) metadata client:
 * 1. Primary: TMDB v3/v4 API resolved via direct Cloudflare 1.1.1.1 / Google 8.8.8.8 DoH
 *    (IPv4-first, immune to ISP DNS poisoning) with TMDB artwork proxied through `wsrv.nl`
 *    (Cloudflare CDN, works on Indian ISPs where `image.tmdb.org` is blocked).
 * 2. Fast circuit breaker: if TMDB is blocked via SNI DPI (2 consecutive connection failures),
 *    immediately switches to Stremio Cinemeta (`v3-cinemeta.strem.io` + `images.metahub.space`)
 *    for 5 minutes so Home rows NEVER hang or show blank placeholders.
 */
internal class TmdbMetadataClient(
    private val apiKeyProvider: () -> String,
    private val enabledProvider: () -> Boolean = { true },
    private val allowCinemetaFallback: Boolean = true,
) {
    private val mapper = ObjectMapper()

    private val dohBootstrapClient = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    private val dohCache: MutableMap<String, Pair<Long, List<InetAddress>>> =
        Collections.synchronizedMap(HashMap())

    private val dohDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            // Use DoH over direct IP 1.1.1.1 / 8.8.8.8 for TMDB so Jio ISP DNS never sinkholes it
            if (hostname.endsWith("themoviedb.org", ignoreCase = true)) {
                val now = System.currentTimeMillis()
                dohCache[hostname]?.let { (exp, addrs) ->
                    if (now < exp && addrs.isNotEmpty()) return addrs
                }
                val resolved = resolveViaDoh(hostname)
                if (resolved.isNotEmpty()) {
                    dohCache[hostname] = (now + 5 * 60_000L) to resolved
                    return resolved
                }
            }
            val sys = Dns.SYSTEM.lookup(hostname)
            val v4 = sys.filterIsInstance<Inet4Address>()
            return if (v4.isNotEmpty()) v4 else sys
        }
    }

    private val client = OkHttpClient.Builder()
        .dns(dohDns)
        .connectTimeout(3200, TimeUnit.MILLISECONDS)
        .readTimeout(4000, TimeUnit.MILLISECONDS)
        .callTimeout(5500, TimeUnit.MILLISECONDS)
        .build()

    private val tmdbConsecutiveNetErrors = AtomicInteger(0)
    private val tmdbBlockedUntilMs = AtomicLong(0L)

    private class CacheEntry<T>(val value: T?)

    private val searchCache: MutableMap<String, CacheEntry<TmdbCardMatch>> =
        Collections.synchronizedMap(object : LinkedHashMap<String, CacheEntry<TmdbCardMatch>>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry<TmdbCardMatch>>?): Boolean =
                size > 500
        })

    private val detailsCache: MutableMap<String, CacheEntry<TmdbFullDetails>> =
        Collections.synchronizedMap(object : LinkedHashMap<String, CacheEntry<TmdbFullDetails>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry<TmdbFullDetails>>?): Boolean =
                size > 200
        })

    fun isConfigured(): Boolean = enabledProvider() && (apiKeyProvider().trim().length >= 16 || allowCinemetaFallback)

    private fun isTmdbAvailableNow(): Boolean =
        apiKeyProvider().trim().length >= 16 && System.currentTimeMillis() >= tmdbBlockedUntilMs.get()

    fun searchCard(parsed: ParsedMediaTitle): TmdbCardMatch? {
        if (!isConfigured()) return null
        val q = parsed.cleanTitle.trim()
        if (q.length < 2) return null

        val key = parsed.cacheKey
        searchCache[key]?.let { return it.value }

        var match: TmdbCardMatch? = null
        if (isTmdbAvailableNow()) {
            match = runCatching {
                if (parsed.isTv) {
                    queryTmdbSearch("search/tv", q, parsed.year, forceTv = true)
                        ?: if (isTmdbAvailableNow()) queryTmdbSearch("search/multi", q, parsed.year, forceTv = null) else null
                } else {
                    queryTmdbSearch("search/movie", q, parsed.year, forceTv = false)
                        ?: if (isTmdbAvailableNow()) queryTmdbSearch("search/multi", q, parsed.year, forceTv = null) else null
                }
            }.getOrNull()
        }

        if (match == null && allowCinemetaFallback) {
            match = runCatching { searchCinemetaCard(q, parsed.year, parsed.isTv) }.getOrNull()
        }

        searchCache[key] = CacheEntry(match)
        return match
    }

    fun fetchFullDetails(match: TmdbCardMatch, season: Int? = null, episode: Int? = null): TmdbFullDetails? {
        if (!isConfigured()) return null
        val detailKey = "${if (match.isTv) "tv" else "m"}:${match.id}:${match.imdbId.orEmpty()}:${season ?: 0}:${episode ?: 0}"
        detailsCache[detailKey]?.let { return it.value }

        var details: TmdbFullDetails? = null
        if (match.id > 0 && isTmdbAvailableNow()) {
            details = runCatching { fetchTmdbFullDetails(match, season, episode) }.getOrNull()
        }
        if (details == null && allowCinemetaFallback && !match.imdbId.isNullOrBlank()) {
            details = runCatching { fetchCinemetaFullDetails(match, season, episode) }.getOrNull()
        }

        detailsCache[detailKey] = CacheEntry(details)
        return details
    }

    // ---- Primary: TMDB ----

    private fun fetchTmdbFullDetails(match: TmdbCardMatch, season: Int?, episode: Int?): TmdbFullDetails? {
        val typePath = if (match.isTv) "tv" else "movie"
        val root = getTmdbJson(
            "$TMDB_BASE_URL/$typePath/${match.id}",
            mapOf("append_to_response" to "credits,videos,external_ids"),
        ) ?: return null

        val title = root.path(if (match.isTv) "name" else "title").asText("").ifBlank { match.title }
        val dateStr = root.path(if (match.isTv) "first_air_date" else "release_date").asText("")
        val year = dateStr.take(4).toIntOrNull() ?: match.year
        val overview = root.path("overview").asText("").takeIf { it.isNotBlank() } ?: match.overview
        val poster = tmdbImageUrl(root.path("poster_path").asText(""), "w500") ?: match.posterUrl
        val backdrop = tmdbImageUrl(root.path("backdrop_path").asText(""), "w1280") ?: match.backdropUrl
        val voteAvg = root.path("vote_average").asDouble(0.0).takeIf { it > 0.0 } ?: match.voteAverage

        val runtime = if (match.isTv) {
            root.path("episode_run_time").firstOrNull()?.asInt(0)?.takeIf { it > 0 }
        } else {
            root.path("runtime").asInt(0).takeIf { it > 0 }
        }

        val genres = root.path("genres").mapNotNull { g ->
            g.path("name").asText("").takeIf { it.isNotBlank() }
        }

        val cast = root.path("credits").path("cast").take(12).mapNotNull { c ->
            val name = c.path("name").asText("").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val character = c.path("character").asText("").takeIf { it.isNotBlank() }
            val profile = tmdbImageUrl(c.path("profile_path").asText(""), "w185")
            TmdbCastMember(name, character, profile)
        }

        val trailerUrl = pickYoutubeTrailer(root.path("videos").path("results"))
        val imdbId = root.path("external_ids").path("imdb_id").asText("").takeIf { it.startsWith("tt") }
            ?: root.path("imdb_id").asText("").takeIf { it.startsWith("tt") }

        var epName: String? = null
        var epOverview: String? = null
        var epStill: String? = null
        if (match.isTv && season != null && episode != null) {
            val epNode = runCatching {
                getTmdbJson("$TMDB_BASE_URL/tv/${match.id}/season/$season/episode/$episode", emptyMap())
            }.getOrNull()
            if (epNode != null) {
                epName = epNode.path("name").asText("").takeIf { it.isNotBlank() }
                epOverview = epNode.path("overview").asText("").takeIf { it.isNotBlank() }
                epStill = tmdbImageUrl(epNode.path("still_path").asText(""), "w780")
            }
        }

        return TmdbFullDetails(
            id = match.id,
            isTv = match.isTv,
            title = title,
            year = year,
            overview = overview,
            posterUrl = poster,
            backdropUrl = backdrop,
            voteAverage = voteAvg,
            runtimeMinutes = runtime,
            genres = genres,
            cast = cast,
            trailerUrl = trailerUrl,
            imdbId = imdbId,
            episodeName = epName,
            episodeOverview = epOverview,
            episodeStillUrl = epStill,
        )
    }

    private fun queryTmdbSearch(endpoint: String, query: String, year: Int?, forceTv: Boolean?): TmdbCardMatch? {
        val params = LinkedHashMap<String, String>()
        params["query"] = query
        params["include_adult"] = "false"
        if (year != null) {
            if (endpoint == "search/movie") params["year"] = year.toString()
            else if (endpoint == "search/tv") params["first_air_date_year"] = year.toString()
        }
        var root = getTmdbJson("$TMDB_BASE_URL/$endpoint", params)
        var results = root?.path("results")?.takeIf { it.isArray && it.size() > 0 }
        if (results == null && year != null && endpoint != "search/multi" && isTmdbAvailableNow()) {
            params.remove("year")
            params.remove("first_air_date_year")
            root = getTmdbJson("$TMDB_BASE_URL/$endpoint", params)
            results = root?.path("results")?.takeIf { it.isArray && it.size() > 0 }
        }
        if (results == null) return null

        val normQuery = normalizeForCompare(query)
        var best: TmdbCardMatch? = null
        var bestScore = -1.0

        for (node in results.take(8)) {
            val mediaType = node.path("media_type").asText("")
            if (mediaType == "person") continue
            val isTv = forceTv ?: (mediaType == "tv")
            val id = node.path("id").asInt(0)
            if (id <= 0) continue

            val title = node.path(if (isTv) "name" else "title").asText("").trim()
            val origTitle = node.path(if (isTv) "original_name" else "original_title").asText("").trim()
            if (title.isBlank()) continue

            val dateStr = node.path(if (isTv) "first_air_date" else "release_date").asText("")
            val resYear = dateStr.take(4).toIntOrNull()
            val poster = tmdbImageUrl(node.path("poster_path").asText(""), "w500")
            val backdrop = tmdbImageUrl(node.path("backdrop_path").asText(""), "w1280")
            val pop = node.path("popularity").asDouble(0.0)
            val voteAvg = node.path("vote_average").asDouble(0.0).takeIf { it > 0.0 }
            val overview = node.path("overview").asText("").takeIf { it.isNotBlank() }

            var score = minOf(pop, 200.0) / 20.0
            val normTitle = normalizeForCompare(title)
            val normOrig = normalizeForCompare(origTitle)
            if (normTitle == normQuery || normOrig == normQuery) score += 60.0
            else if (normTitle.startsWith(normQuery) || normQuery.startsWith(normTitle)) score += 25.0

            if (year != null && resYear != null) {
                score += when (kotlin.math.abs(year - resYear)) {
                    0 -> 45.0
                    1 -> 20.0
                    else -> -15.0
                }
            }
            if (poster != null) score += 10.0

            if (score > bestScore) {
                bestScore = score
                best = TmdbCardMatch(
                    id = id,
                    isTv = isTv,
                    title = title,
                    year = resYear,
                    posterUrl = poster,
                    backdropUrl = backdrop,
                    voteAverage = voteAvg,
                    overview = overview,
                )
            }
        }
        return best
    }

    private fun getTmdbJson(url: String, params: Map<String, String>): JsonNode? {
        if (!isTmdbAvailableNow()) return null
        val apiKey = apiKeyProvider().trim()
        if (apiKey.length < 16) return null
        val isBearer = apiKey.startsWith("eyJ")

        val httpUrl = url.toHttpUrl().newBuilder().apply {
            if (!isBearer) addQueryParameter("api_key", apiKey)
            for ((k, v) in params) addQueryParameter(k, v)
        }.build()

        val req = Request.Builder()
            .url(httpUrl)
            .header("Accept", "application/json")
            .apply { if (isBearer) header("Authorization", "Bearer $apiKey") }
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                tmdbConsecutiveNetErrors.set(0)
                if (!resp.isSuccessful) return null
                val body = resp.body.string()
                if (body.isBlank()) null else mapper.readTree(body)
            }
        } catch (_: Throwable) {
            val fails = tmdbConsecutiveNetErrors.incrementAndGet()
            if (fails >= 2) {
                // TMDB is blocked/unreachable on this ISP (e.g. Jio SNI/TCP block); cool off for 5 minutes
                tmdbBlockedUntilMs.set(System.currentTimeMillis() + 5 * 60_000L)
            }
            null
        }
    }

    // ---- Jio-proof Fallback: Stremio Cinemeta (v3-cinemeta.strem.io + images.metahub.space) ----

    internal fun searchCinemetaCard(query: String, year: Int?, isTv: Boolean): TmdbCardMatch? {
        val types = if (isTv) listOf("series", "movie") else listOf("movie", "series")
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val normQuery = normalizeForCompare(query)

        for (type in types) {
            val url = "$CINEMETA_BASE/catalog/$type/top/search=$encoded.json"
            val root = getPlainJson(url) ?: continue
            val metas = root.path("metas").takeIf { it.isArray && it.size() > 0 } ?: continue

            var best: TmdbCardMatch? = null
            var bestScore = -1.0
            for (m in metas.take(8)) {
                val imdbId = m.path("id").asText("").takeIf { it.startsWith("tt") } ?: continue
                val title = m.path("name").asText("").trim()
                if (title.isBlank()) continue
                val rel = m.path("releaseInfo").asText("")
                val resYear = rel.take(4).toIntOrNull()
                val poster = m.path("poster").asText("").takeIf { it.startsWith("http") }
                    ?.replace("/poster/small/", "/poster/medium/")
                    ?: "https://images.metahub.space/poster/medium/$imdbId/img"
                val bg = m.path("background").asText("").takeIf { it.startsWith("http") }
                    ?: "https://images.metahub.space/background/medium/$imdbId/img"

                var score = 0.0
                val normTitle = normalizeForCompare(title)
                if (normTitle == normQuery) score += 60.0
                else if (normTitle.startsWith(normQuery) || normQuery.startsWith(normTitle)) score += 25.0
                if (year != null && resYear != null) {
                    score += when (kotlin.math.abs(year - resYear)) {
                        0 -> 45.0
                        1 -> 20.0
                        else -> -15.0
                    }
                }
                if (score > bestScore) {
                    bestScore = score
                    best = TmdbCardMatch(
                        id = 0,
                        isTv = (type == "series"),
                        title = title,
                        year = resYear,
                        posterUrl = poster,
                        backdropUrl = bg,
                        voteAverage = m.path("imdbRating").asText("").toDoubleOrNull(),
                        overview = m.path("description").asText("").takeIf { it.isNotBlank() },
                        imdbId = imdbId,
                    )
                }
            }
            if (best != null) return best
        }
        return null
    }

    private fun fetchCinemetaFullDetails(match: TmdbCardMatch, season: Int?, episode: Int?): TmdbFullDetails? {
        val imdbId = match.imdbId ?: return null
        val type = if (match.isTv) "series" else "movie"
        val root = getPlainJson("$CINEMETA_BASE/meta/$type/$imdbId.json") ?: return null
        val meta = root.path("meta").takeIf { it.isObject } ?: return null

        val title = meta.path("name").asText("").ifBlank { match.title }
        val year = meta.path("releaseInfo").asText("").take(4).toIntOrNull() ?: match.year
        val overview = meta.path("description").asText("").takeIf { it.isNotBlank() } ?: match.overview
        val poster = meta.path("poster").asText("").takeIf { it.startsWith("http") }
            ?.replace("/poster/small/", "/poster/medium/")
            ?: match.posterUrl
        val backdrop = meta.path("background").asText("").takeIf { it.startsWith("http") } ?: match.backdropUrl
        val voteAvg = meta.path("imdbRating").asText("").toDoubleOrNull() ?: match.voteAverage
        val runtime = Regex("\\d+").find(meta.path("runtime").asText(""))?.value?.toIntOrNull()
        val genres = meta.path("genres").mapNotNull { it.asText("").takeIf { g -> g.isNotBlank() } }
        val cast = meta.path("cast").take(12).mapNotNull {
            val n = it.asText("").trim()
            if (n.isNotBlank()) TmdbCastMember(n, null, null) else null
        }
        val trailerUrl = meta.path("trailers").firstOrNull()?.path("source")?.asText("")
            ?.takeIf { it.isNotBlank() }?.let { "https://www.youtube.com/watch?v=$it" }

        var epName: String? = null
        var epOverview: String? = null
        var epStill: String? = null
        if (match.isTv && season != null && episode != null) {
            val videos = meta.path("videos")
            if (videos.isArray) {
                val ep = videos.firstOrNull {
                    it.path("season").asInt(-1) == season && it.path("episode").asInt(-1) == episode
                }
                if (ep != null) {
                    epName = ep.path("name").asText("").takeIf { it.isNotBlank() }
                        ?: ep.path("title").asText("").takeIf { it.isNotBlank() }
                    epOverview = ep.path("overview").asText("").takeIf { it.isNotBlank() }
                    epStill = ep.path("thumbnail").asText("").takeIf { it.startsWith("http") }
                }
            }
        }

        return TmdbFullDetails(
            id = 0,
            isTv = match.isTv,
            title = title,
            year = year,
            overview = overview,
            posterUrl = poster,
            backdropUrl = backdrop,
            voteAverage = voteAvg,
            runtimeMinutes = runtime,
            genres = genres,
            cast = cast,
            trailerUrl = trailerUrl,
            imdbId = imdbId,
            episodeName = epName,
            episodeOverview = epOverview,
            episodeStillUrl = epStill,
        )
    }

    private fun getPlainJson(url: String): JsonNode? = runCatching {
        val req = Request.Builder().url(url).header("Accept", "application/json").build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body.string()
            if (body.isBlank()) null else mapper.readTree(body)
        }
    }.getOrNull()

    private fun resolveViaDoh(hostname: String): List<InetAddress> {
        val urls = listOf(
            "https://1.1.1.1/dns-query?name=$hostname&type=A",
            "https://8.8.8.8/resolve?name=$hostname&type=A",
        )
        for (u in urls) {
            val addrs = runCatching {
                val req = Request.Builder().url(u).header("Accept", "application/dns-json").build()
                dohBootstrapClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val tree = mapper.readTree(resp.body.string())
                    val out = ArrayList<InetAddress>()
                    for (ans in tree.path("Answer")) {
                        if (ans.path("type").asInt(0) == 1) {
                            val ip = ans.path("data").asText("").trim()
                            if (ip.isNotBlank()) out.add(InetAddress.getByName(ip))
                        }
                    }
                    out
                }
            }.getOrDefault(emptyList())
            if (addrs.isNotEmpty()) return addrs
        }
        return emptyList()
    }

    private fun pickYoutubeTrailer(videosNode: JsonNode): String? {
        if (!videosNode.isArray) return null
        var fallbackKey: String? = null
        for (v in videosNode) {
            if (!v.path("site").asText("").equals("YouTube", ignoreCase = true)) continue
            val key = v.path("key").asText("").takeIf { it.isNotBlank() } ?: continue
            val type = v.path("type").asText("")
            val official = v.path("official").asBoolean(false)
            if (type.equals("Trailer", ignoreCase = true) && official) {
                return "https://www.youtube.com/watch?v=$key"
            }
            if (type.equals("Trailer", ignoreCase = true) && fallbackKey == null) {
                fallbackKey = key
            } else if (fallbackKey == null) {
                fallbackKey = key
            }
        }
        return fallbackKey?.let { "https://www.youtube.com/watch?v=$it" }
    }

    companion object {
        private const val TMDB_BASE_URL = "https://api.themoviedb.org/3"
        private const val CINEMETA_BASE = "https://v3-cinemeta.strem.io"

        /**
         * Proxies TMDB image paths through `wsrv.nl` (Cloudflare's global image CDN) so HD posters,
         * backdrops, and actor portraits load reliably even on Indian ISPs (Jio 4G/5G/Fiber) that
         * block `image.tmdb.org`.
         */
        internal fun tmdbImageUrl(path: String?, size: String): String? {
            val clean = path?.trim().orEmpty()
            if (clean.isBlank() || clean == "null") return null
            val normalizedPath = if (clean.startsWith("/")) clean else "/$clean"
            return "https://wsrv.nl/?url=image.tmdb.org/t/p/$size$normalizedPath"
        }

        private fun normalizeForCompare(s: String): String =
            s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), " ").trim()
    }
}
