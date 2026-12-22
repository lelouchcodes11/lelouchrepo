package com.lelouch.tmplayer

import android.content.Context
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lelouch.tmplayer.mtproto.MtCrypto
import com.lelouch.tmplayer.mtproto.PeerKind
import com.lelouch.tmplayer.mtproto.TelegramChat
import com.lelouch.tmplayer.mtproto.TelegramClient
import com.lelouch.tmplayer.mtproto.TelegramVideoItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * CloudStream [MainAPI] provider for TMPlayer:
 * - Each selected Telegram chat in Settings becomes its own horizontal Home catalog row.
 * - Enriches Telegram videos with TMDB HD posters, backdrops, ratings, plots, genres,
 *   cast photos, and trailers for a native TMPlayer visual experience.
 * - Streams video chunks on demand via [getVideoInterceptor] with instant seeking.
 */
internal class TMPlayerProvider(private val appContext: Context) : MainAPI() {
    override var mainUrl = "https://core.telegram.org"
    override var name = "TMPlayer"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Others,
    )

    private val prefs = TMPlayerPrefs(appContext)
    private val clientLock = Any()

    @Volatile
    private var cachedFingerprint: String = ""

    @Volatile
    private var cachedClient: TelegramClient? = null

    private val tmdbClient = TmdbMetadataClient(
        apiKeyProvider = { prefs.tmdbApiKey() },
        enabledProvider = { prefs.isTmdbEnabled() },
    )

    private val itemCache = ConcurrentHashMap<String, TelegramVideoItem>()
    private val pageOffsets = ConcurrentHashMap<String, Int>()
    private val thumbDataUriCache = ConcurrentHashMap<String, String>()

    private val streamInterceptor = TelegramStreamInterceptor(
        clientProvider = { getClient() },
        itemLookup = { key -> itemCache[key] },
        itemUpdater = { key, updated -> itemCache[key] = updated },
    )

    private fun getClient(): TelegramClient {
        val fp = prefs.authFingerprint()
        val existing = cachedClient
        if (existing != null && cachedFingerprint == fp) return existing
        synchronized(clientLock) {
            val freshFp = prefs.authFingerprint()
            val cur = cachedClient
            if (cur != null && cachedFingerprint == freshFp) return cur
            runCatching { cur?.closeAll() }
            val created = TelegramClient(prefs)
            cachedClient = created
            cachedFingerprint = freshFp
            return created
        }
    }

    /**
     * Dynamically exposes one horizontal catalog row per Telegram chat selected in Settings.
     * Uses vertical poster cards (`horizontalImages = false`) when TMDB enrichment is active.
     */
    override val mainPage: List<MainPageData>
        get() {
            val client = getClient()
            if (!client.isLoggedIn()) {
                return listOf(MainPageData("Sign in via TMPlayer Settings", SETUP_LOGIN))
            }
            val selected = prefs.loadSelectedChats()
            if (selected.isEmpty()) {
                return listOf(MainPageData("Select Telegram Chats in TMPlayer Settings", SETUP_CHATS))
            }
            val useVerticalPosters = tmdbClient.isConfigured()
            return selected.map { chat ->
                MainPageData(name = chat.title, data = chat.storageKey, horizontalImages = !useVerticalPosters)
            }
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val useVerticalPosters = tmdbClient.isConfigured()
        val data = request.data
        if (data == SETUP_LOGIN || data == SETUP_CHATS) {
            return newHomePageResponse(
                HomePageList(request.name, emptyList(), isHorizontalImages = !useVerticalPosters),
                hasNext = false,
            )
        }
        val chat = resolveSelectedChat(data) ?: return newHomePageResponse(
            HomePageList(request.name, emptyList(), isHorizontalImages = !useVerticalPosters),
            hasNext = false,
        )

        val client = getClient()
        if (!client.isLoggedIn()) {
            return newHomePageResponse(
                HomePageList(request.name, emptyList(), isHorizontalImages = !useVerticalPosters),
                hasNext = false,
            )
        }

        val offsetId = if (page <= 1) 0 else (pageOffsets["$data:${page - 1}"] ?: 0)
        if (page > 1 && offsetId == 0) {
            return newHomePageResponse(
                HomePageList(request.name, emptyList(), isHorizontalImages = !useVerticalPosters),
                hasNext = false,
            )
        }

        val videos = try {
            withContext(Dispatchers.IO) {
                client.listChatVideos(chat = chat, query = "", offsetId = offsetId, limit = PAGE_SIZE)
            }
        } catch (t: Throwable) {
            val msg = (t.message ?: t.javaClass.simpleName).take(80)
            val errCard = newMovieSearchResponse("Telegram error: $msg", "$mainUrl/tmplayer/error", TvType.Others)
            return newHomePageResponse(
                HomePageList(request.name, listOf(errCard), isHorizontalImages = !useVerticalPosters),
                hasNext = false,
            )
        }

        val nextOffset = videos.minOfOrNull { it.msgId } ?: 0
        if (nextOffset > 0 && videos.size >= PAGE_SIZE) {
            pageOffsets["$data:$page"] = nextOffset
        } else {
            pageOffsets.remove("$data:$page")
        }

        val cards = enrichAndBuildCards(videos, chat.title)
        return newHomePageResponse(
            list = HomePageList(request.name, cards, isHorizontalImages = !useVerticalPosters),
            hasNext = videos.size >= PAGE_SIZE && nextOffset > 0,
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val client = getClient()
        if (!client.isLoggedIn()) return emptyList()
        val selected = prefs.loadSelectedChats()
        if (selected.isEmpty()) return emptyList()

        val found = ArrayList<Pair<TelegramVideoItem, String>>()
        withContext(Dispatchers.IO) {
            for (chat in selected) {
                val hits = runCatching {
                    client.listChatVideos(chat = chat, query = q, offsetId = 0, limit = 15)
                }.getOrDefault(emptyList())
                for (item in hits) {
                    found.add(item to chat.title)
                }
            }
        }
        return enrichAndBuildCardsPaired(found)
    }

    override suspend fun load(url: String): LoadResponse? {
        val item = resolveItemFromUrl(url) ?: return null
        val itemKey = itemCacheKey(item)
        itemCache[itemKey] = item

        val chatTitle = prefs.loadSelectedChats()
            .firstOrNull { it.kind == item.chatKind && it.id == item.chatId }
            ?.title
            ?: "Telegram"

        val parsed = MediaTitleParser.parse(item.fileName, item.caption)
        val tmdbDetails = withContext(Dispatchers.IO) {
            val match = tmdbClient.searchCard(parsed) ?: return@withContext null
            tmdbClient.fetchFullDetails(match, parsed.season, parsed.episode)
        }

        val displayTitle = formatDisplayTitle(tmdbDetails?.title, parsed, item.bestTitle, tmdbDetails?.episodeName)
        val fileSummary = buildString {
            append("Telegram Chat: ").append(chatTitle)
            append("  •  Size: ").append(TMPlayerFormatting.formatFileSize(item.size))
            if (item.width > 0 && item.height > 0) {
                append("  •  ").append(item.width).append("×").append(item.height)
            }
            if (item.durationSec > 0) {
                append("  •  ").append(TMPlayerFormatting.formatDuration(item.durationSec.toLong()))
            }
            if (item.fileName.isNotBlank()) {
                append("\nFile: ").append(item.fileName)
            }
            if (item.caption.isNotBlank() && item.caption.trim() != item.bestTitle) {
                append("\n").append(item.caption.trim())
            }
        }

        val plotText = buildString {
            val epOverview = tmdbDetails?.episodeOverview
            val mainOverview = tmdbDetails?.overview
            if (!epOverview.isNullOrBlank()) {
                append(epOverview.trim())
                if (!mainOverview.isNullOrBlank() && mainOverview.trim() != epOverview.trim()) {
                    append("\n\n").append(mainOverview.trim())
                }
                append("\n\n").append(fileSummary)
            } else if (!mainOverview.isNullOrBlank()) {
                append(mainOverview.trim())
                append("\n\n").append(fileSummary)
            } else {
                append(fileSummary)
            }
        }

        val tags = buildList {
            if (tmdbDetails != null) addAll(tmdbDetails.genres)
            val ext = item.fileName.substringAfterLast('.', "").uppercase(Locale.ROOT)
            if (ext.isNotBlank() && ext.length <= 5) add(ext)
            if (item.height >= 2160) add("4K") else if (item.height >= 1080) add("1080p") else if (item.height >= 720) add("720p")
            add(chatTitle)
        }.distinct()

        val fallbackPoster = withContext(Dispatchers.IO) {
            if (tmdbDetails?.posterUrl != null) null else posterDataUriFor(item, fetchMediumThumb = true)
        }
        val finalPoster = tmdbDetails?.posterUrl ?: fallbackPoster
        val finalBackdrop = tmdbDetails?.backdropUrl ?: tmdbDetails?.episodeStillUrl ?: finalPoster

        val streamUrl = TelegramStreamInterceptor.buildStreamUrl(
            itemKey = itemKey,
            safeFileName = item.fileName.ifBlank { "${item.docId}.mp4" },
        )

        val tvType = if (tmdbDetails?.isTv == true || parsed.isTv) TvType.TvSeries else TvType.Movie
        return newMovieLoadResponse(
            name = displayTitle,
            url = url,
            type = tvType,
            dataUrl = streamUrl,
        ) {
            this.posterUrl = finalPoster
            this.backgroundPosterUrl = finalBackdrop
            this.plot = plotText
            this.tags = tags
            this.year = tmdbDetails?.year ?: parsed.year ?: TMPlayerFormatting.extractYear(item.bestTitle + " " + item.fileName)
            val mins = tmdbDetails?.runtimeMinutes
                ?: if (item.durationSec >= 60.0) (item.durationSec / 60.0).toInt() else null
            if (mins != null && mins > 0) this.duration = mins

            tmdbDetails?.voteAverage?.let { avg ->
                if (avg > 0.0) this.score = Score.from10(avg)
            }
            if (tmdbDetails != null && tmdbDetails.cast.isNotEmpty()) {
                this.actors = tmdbDetails.cast.map { member ->
                    ActorData(
                        actor = Actor(member.name, member.profileUrl),
                        roleString = member.character,
                    )
                }
            }
            tmdbDetails?.imdbId?.let { addImdbId(it) }
            tmdbDetails?.id?.takeIf { it > 0 }?.let { addTMDbId(it.toString()) }
            tmdbDetails?.trailerUrl?.let { trailer ->
                runCatching { addTrailer(trailer) }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val itemKey = TelegramStreamInterceptor.extractItemKey(data) ?: return false
        var item = itemCache[itemKey]
        if (item == null) {
            val parsed = parseCacheKey(itemKey)
            if (parsed != null) {
                val chat = prefs.loadSelectedChats().firstOrNull { it.kind == parsed.first && it.id == parsed.second }
                if (chat != null) {
                    item = withContext(Dispatchers.IO) {
                        runCatching { getClient().refreshMessageVideo(chat, parsed.third) }.getOrNull()
                    }
                    if (item != null) itemCache[itemKey] = item
                }
            }
        }
        val video = item ?: return false
        val quality = inferQualityValue(video.height, video.fileName)
        val label = buildString {
            append("TMPlayer Telegram")
            if (video.height > 0) append(" (${video.height}p)")
            append(" • ").append(TMPlayerFormatting.formatFileSize(video.size))
        }
        callback(
            newExtractorLink(
                source = name,
                name = label,
                url = data,
                type = ExtractorLinkType.VIDEO,
            ) {
                this.quality = quality
            },
        )
        return true
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        if (extractorLink.url.startsWith(TelegramStreamInterceptor.STREAM_URL_PREFIX)) {
            return streamInterceptor
        }
        return null
    }

    private suspend fun enrichAndBuildCards(items: List<TelegramVideoItem>, chatTitle: String): List<SearchResponse> =
        enrichAndBuildCardsPaired(items.map { it to chatTitle })

    private suspend fun enrichAndBuildCardsPaired(items: List<Pair<TelegramVideoItem, String>>): List<SearchResponse> {
        if (items.isEmpty()) return emptyList()
        if (!tmdbClient.isConfigured()) {
            return items.map { (item, chatTitle) -> toSearchResponse(item, chatTitle, null, null) }
        }
        val gate = Semaphore(6)
        val enriched = withTimeoutOrNull(7_500L) {
            coroutineScope {
                items.map { (item, chatTitle) ->
                    async(Dispatchers.IO) {
                        val parsed = MediaTitleParser.parse(item.fileName, item.caption)
                        val tmdb = runCatching {
                            gate.withPermit { tmdbClient.searchCard(parsed) }
                        }.getOrNull()
                        toSearchResponse(item, chatTitle, parsed, tmdb)
                    }
                }.awaitAll()
            }
        }
        return enriched ?: items.map { (item, chatTitle) ->
            val parsed = MediaTitleParser.parse(item.fileName, item.caption)
            toSearchResponse(item, chatTitle, parsed, null)
        }
    }

    private fun toSearchResponse(
        item: TelegramVideoItem,
        chatTitle: String,
        parsed: ParsedMediaTitle?,
        tmdb: TmdbCardMatch?,
    ): SearchResponse {
        val key = itemCacheKey(item)
        itemCache[key] = item
        val url = buildItemUrl(item, chatTitle)
        val poster = tmdb?.posterUrl ?: posterDataUriFor(item, fetchMediumThumb = false)
        val title = formatDisplayTitle(tmdb?.title, parsed, item.bestTitle, null)
        val tvType = if (tmdb?.isTv == true || parsed?.isTv == true) TvType.TvSeries else TvType.Movie
        return newMovieSearchResponse(
            name = title,
            url = url,
            type = tvType,
        ) {
            this.posterUrl = poster
            this.quality = inferSearchQuality(item.height, item.fileName)
            this.year = tmdb?.year ?: parsed?.year ?: TMPlayerFormatting.extractYear(item.bestTitle + " " + item.fileName)
        }
    }

    private fun formatDisplayTitle(
        tmdbTitle: String?,
        parsed: ParsedMediaTitle?,
        fallback: String,
        episodeName: String?,
    ): String {
        val base = tmdbTitle?.takeIf { it.isNotBlank() } ?: parsed?.cleanTitle?.takeIf { it.isNotBlank() } ?: fallback
        val epTag = when {
            parsed?.season != null && parsed.episode != null ->
                String.format(Locale.US, "S%02dE%02d", parsed.season, parsed.episode)
            parsed?.episode != null ->
                String.format(Locale.US, "E%02d", parsed.episode)
            else -> null
        }
        return buildString {
            append(base)
            if (epTag != null && !base.contains(epTag, ignoreCase = true)) {
                append(" ").append(epTag)
            }
            if (!episodeName.isNullOrBlank()) {
                append(" — ").append(episodeName)
            }
        }
    }

    private fun posterDataUriFor(item: TelegramVideoItem, fetchMediumThumb: Boolean): String? {
        val cacheKey = "${item.docId}:${if (fetchMediumThumb) "m" else "s"}"
        thumbDataUriCache[cacheKey]?.let { return it }

        if (fetchMediumThumb && !item.preferredThumbType.isNullOrBlank()) {
            val medium = runCatching {
                getClient().downloadFileChunk(
                    dcId = item.dcId,
                    docId = item.docId,
                    accessHash = item.docAccessHash,
                    fileReference = item.fileReference,
                    offset = 0L,
                    limit = 524_288,
                    thumbSize = item.preferredThumbType,
                )
            }.getOrNull()
            if (medium != null && medium.size > 100) {
                val uri = "data:image/jpeg;base64,${MtCrypto.base64Encode(medium)}"
                thumbDataUriCache[cacheKey] = uri
                return uri
            }
        }

        val stripped = item.strippedThumb ?: return null
        val jpeg = MtCrypto.strippedThumbToJpeg(stripped) ?: return null
        val uri = "data:image/jpeg;base64,${MtCrypto.base64Encode(jpeg)}"
        thumbDataUriCache[cacheKey] = uri
        return uri
    }

    private fun resolveSelectedChat(storageKey: String): TelegramChat? {
        val fromPrefs = prefs.loadSelectedChats().firstOrNull { it.storageKey == storageKey }
        if (fromPrefs != null) return fromPrefs
        val parts = storageKey.split(':')
        if (parts.size != 3) return null
        val kind = PeerKind.fromCode(parts[0])
        val id = parts[1].toLongOrNull() ?: return null
        val hash = parts[2].toLongOrNull() ?: return null
        return TelegramChat(kind, id, hash, "Chat $id")
    }

    private suspend fun resolveItemFromUrl(url: String): TelegramVideoItem? {
        val token = url.removePrefix(ITEM_URL_PREFIX)
        val key = token.substringBefore('/')
        itemCache[key]?.let { return it }
        val payloadB64 = token.substringAfter('/', "")
        if (payloadB64.isNotBlank()) {
            val decoded = decodeItemDescriptor(payloadB64)
            if (decoded != null) {
                val chat = TelegramChat(decoded.kind, decoded.chatId, decoded.chatAccessHash, "")
                val fresh = withContext(Dispatchers.IO) {
                    runCatching { getClient().refreshMessageVideo(chat, decoded.msgId) }.getOrNull()
                }
                if (fresh != null) return fresh
            }
        }
        return null
    }

    companion object {
        private const val SETUP_LOGIN = "setup://login"
        private const val SETUP_CHATS = "setup://chats"
        private const val ITEM_URL_PREFIX = "https://core.telegram.org/tmplayer/item/"
        private const val PAGE_SIZE = 24
        private val jsonMapper = ObjectMapper()

        internal fun itemCacheKey(item: TelegramVideoItem): String =
            "${item.chatKind.code}_${item.chatId}_${item.msgId}"

        private fun parseCacheKey(key: String): Triple<PeerKind, Long, Int>? {
            val parts = key.split('_')
            if (parts.size != 3) return null
            val kind = PeerKind.fromCode(parts[0])
            val chatId = parts[1].toLongOrNull() ?: return null
            val msgId = parts[2].toIntOrNull() ?: return null
            return Triple(kind, chatId, msgId)
        }

        private data class ItemDescriptor(val kind: PeerKind, val chatId: Long, val chatAccessHash: Long, val msgId: Int)

        private fun buildItemUrl(item: TelegramVideoItem, chatTitle: String): String {
            val key = itemCacheKey(item)
            val node = jsonMapper.createObjectNode()
                .put("k", item.chatKind.code)
                .put("c", item.chatId)
                .put("h", item.chatAccessHash)
                .put("m", item.msgId)
                .put("t", chatTitle.take(40))
            val b64 = MtCrypto.base64Encode(jsonMapper.writeValueAsBytes(node), urlSafeNoPad = true)
            return "$ITEM_URL_PREFIX$key/$b64"
        }

        private fun decodeItemDescriptor(b64: String): ItemDescriptor? = runCatching {
            val bytes = MtCrypto.base64Decode(b64)
            val node = jsonMapper.readTree(bytes)
            ItemDescriptor(
                kind = PeerKind.fromCode(node.path("k").asText("channel")),
                chatId = node.path("c").asLong(),
                chatAccessHash = node.path("h").asLong(),
                msgId = node.path("m").asInt(),
            )
        }.getOrNull()

        internal fun inferQualityValue(height: Int, fileName: String): Int {
            if (height >= 2100) return Qualities.P2160.value
            if (height >= 1400) return Qualities.P1440.value
            if (height >= 1000) return Qualities.P1080.value
            if (height >= 700) return Qualities.P720.value
            if (height >= 460) return Qualities.P480.value
            val lower = fileName.lowercase(Locale.ROOT)
            return when {
                "2160p" in lower || "4k" in lower || "uhd" in lower -> Qualities.P2160.value
                "1440p" in lower -> Qualities.P1440.value
                "1080p" in lower -> Qualities.P1080.value
                "720p" in lower -> Qualities.P720.value
                "480p" in lower -> Qualities.P480.value
                else -> Qualities.Unknown.value
            }
        }

        internal fun inferSearchQuality(height: Int, fileName: String): SearchQuality? {
            val lower = fileName.lowercase(Locale.ROOT)
            return when {
                height >= 2100 || "2160p" in lower || "4k" in lower -> SearchQuality.UHD
                height >= 1000 || "1080p" in lower -> SearchQuality.HD
                height >= 700 || "720p" in lower -> SearchQuality.HD
                "cam" in lower -> SearchQuality.Cam
                "webrip" in lower || "web-dl" in lower -> SearchQuality.WebRip
                else -> null
            }
        }
    }
}

internal object TMPlayerFormatting {
    private val YEAR_REGEX = Regex("\\b(19\\d{2}|20\\d{2})\\b")

    fun extractYear(text: String): Int? =
        YEAR_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()

    fun formatFileSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatDuration(totalSec: Long): String {
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format(Locale.US, "%dh %02dm", h, m) else String.format(Locale.US, "%dm %02ds", m, s)
    }
}
