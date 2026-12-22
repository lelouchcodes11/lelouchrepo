package com.lelouch.tmplayer

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit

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
 * Parses noisy Telegram video filenames & captions into clean TMDB search queries,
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

    // Cut-off markers where release metadata begins (everything from the first match onward is dropped)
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

        // 1. Season / Episode detection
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

        // 2. Release year detection (avoid cutting titles that start with a year like "1917" or "2012",
        //    or titles with a year in the middle like "Kalki 2898 AD (2024)" — note 2898 doesn't match 19xx/20xx!)
        var year: Int? = null
        val parenYear = PAREN_YEAR_REGEX.find(work)
        if (parenYear != null) {
            year = parenYear.groupValues[1].toIntOrNull()
            if (parenYear.range.first >= 2) applyCut(parenYear.range.first)
        } else {
            // Find the last plausible release year that isn't at index 0
            val years = BARE_YEAR_REGEX.findAll(work).toList()
            val candidate = years.lastOrNull { it.range.first >= 2 }
            if (candidate != null) {
                year = candidate.groupValues[1].toIntOrNull()
                applyCut(candidate.range.first)
            }
        }

        // 3. Quality / codec / language cut-off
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
        // Strip leading/trailing emojis and decorative symbols while keeping letters, digits, punctuation
        out = out.replace(Regex("[\\u2600-\\u27BF\\uD83C-\\uDBFF\\uDC00-\\uDFFF]+"), " ")
        return out.replace(Regex("\\s+"), " ").trim()
    }
}

/**
 * Lightweight TMDB v3/v4 REST client with in-memory LRU caching for HD posters,
 * backdrops, ratings, plots, genres, cast photos, and trailers.
 */
internal class TmdbMetadataClient(
    private val apiKeyProvider: () -> String,
    private val enabledProvider: () -> Boolean = { true },
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private val mapper = ObjectMapper()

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

    fun isConfigured(): Boolean = enabledProvider() && apiKeyProvider().trim().length >= 16

    fun searchCard(parsed: ParsedMediaTitle): TmdbCardMatch? {
        if (!isConfigured()) return null
        val q = parsed.cleanTitle.trim()
        if (q.length < 2) return null

        val key = parsed.cacheKey
        searchCache[key]?.let { return it.value }

        val match = runCatching {
            if (parsed.isTv) {
                querySearch("search/tv", q, parsed.year, forceTv = true)
                    ?: querySearch("search/multi", q, parsed.year, forceTv = null)
            } else {
                querySearch("search/movie", q, parsed.year, forceTv = false)
                    ?: querySearch("search/multi", q, parsed.year, forceTv = null)
            }
        }.getOrNull()

        searchCache[key] = CacheEntry(match)
        return match
    }

    fun fetchFullDetails(match: TmdbCardMatch, season: Int? = null, episode: Int? = null): TmdbFullDetails? {
        if (!isConfigured()) return null
        val detailKey = "${if (match.isTv) "tv" else "m"}:${match.id}:${season ?: 0}:${episode ?: 0}"
        detailsCache[detailKey]?.let { return it.value }

        val details = runCatching {
            val typePath = if (match.isTv) "tv" else "movie"
            val root = getJson(
                "$BASE_URL/$typePath/${match.id}",
                mapOf("append_to_response" to "credits,videos,external_ids"),
            ) ?: return@runCatching null

            val title = root.path(if (match.isTv) "name" else "title").asText("").ifBlank { match.title }
            val dateStr = root.path(if (match.isTv) "first_air_date" else "release_date").asText("")
            val year = dateStr.take(4).toIntOrNull() ?: match.year
            val overview = root.path("overview").asText("").takeIf { it.isNotBlank() } ?: match.overview
            val poster = imageUrl(root.path("poster_path").asText(""), "w500") ?: match.posterUrl
            val backdrop = imageUrl(root.path("backdrop_path").asText(""), "w1280") ?: match.backdropUrl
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
                val profile = imageUrl(c.path("profile_path").asText(""), "w185")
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
                    getJson("$BASE_URL/tv/${match.id}/season/$season/episode/$episode", emptyMap())
                }.getOrNull()
                if (epNode != null) {
                    epName = epNode.path("name").asText("").takeIf { it.isNotBlank() }
                    epOverview = epNode.path("overview").asText("").takeIf { it.isNotBlank() }
                    epStill = imageUrl(epNode.path("still_path").asText(""), "w780")
                }
            }

            TmdbFullDetails(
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
        }.getOrNull()

        detailsCache[detailKey] = CacheEntry(details)
        return details
    }

    private fun querySearch(endpoint: String, query: String, year: Int?, forceTv: Boolean?): TmdbCardMatch? {
        val params = LinkedHashMap<String, String>()
        params["query"] = query
        params["include_adult"] = "false"
        if (year != null) {
            if (endpoint == "search/movie") params["year"] = year.toString()
            else if (endpoint == "search/tv") params["first_air_date_year"] = year.toString()
        }
        var root = getJson("$BASE_URL/$endpoint", params)
        var results = root?.path("results")?.takeIf { it.isArray && it.size() > 0 }
        // Retry without year filter if strict year returned zero results (e.g. festival vs theatrical year off by 1)
        if (results == null && year != null && endpoint != "search/multi") {
            params.remove("year")
            params.remove("first_air_date_year")
            root = getJson("$BASE_URL/$endpoint", params)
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
            val poster = imageUrl(node.path("poster_path").asText(""), "w500")
            val backdrop = imageUrl(node.path("backdrop_path").asText(""), "w1280")
            val pop = node.path("popularity").asDouble(0.0)
            val voteAvg = node.path("vote_average").asDouble(0.0).takeIf { it > 0.0 }
            val overview = node.path("overview").asText("").takeIf { it.isNotBlank() }

            var score = minOf(pop, 200.0) / 20.0
            val normTitle = normalizeForCompare(title)
            val normOrig = normalizeForCompare(origTitle)
            if (normTitle == normQuery || normOrig == normQuery) score += 60.0
            else if (normTitle.startsWith(normQuery) || normQuery.startsWith(normTitle)) score += 25.0

            if (year != null && resYear != null) {
                val diff = kotlin.math.abs(year - resYear)
                score += when (diff) {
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

    private fun getJson(url: String, params: Map<String, String>): JsonNode? {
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

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            return mapper.readTree(body)
        }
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
        private const val BASE_URL = "https://api.themoviedb.org/3"
        private const val IMG_BASE = "https://image.tmdb.org/t/p/"

        internal fun imageUrl(path: String?, size: String): String? {
            val clean = path?.trim().orEmpty()
            if (clean.isBlank() || clean == "null") return null
            return "$IMG_BASE$size$clean"
        }

        private fun normalizeForCompare(s: String): String =
            s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), " ").trim()
    }
}
