package com.lelouch.tmplayer

import android.content.Context
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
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
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * CloudStream [MainAPI] provider for TMPlayer:
 * - Each selected Telegram chat in Settings becomes its own horizontal Home catalog row.
 * - Supports paginated browsing per chat, cross-chat search, rich metadata display,
 *   and instant-seeking direct MTProto streaming via [getVideoInterceptor].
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
     * CloudStream Desktop refreshes `mainPage` automatically when Settings closes.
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
            return selected.map { chat ->
                MainPageData(name = chat.title, data = chat.storageKey, horizontalImages = true)
            }
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        if (data == SETUP_LOGIN || data == SETUP_CHATS) {
            return newHomePageResponse(HomePageList(request.name, emptyList(), isHorizontalImages = true), hasNext = false)
        }
        val chat = resolveSelectedChat(data) ?: return newHomePageResponse(
            HomePageList(request.name, emptyList(), isHorizontalImages = true),
            hasNext = false,
        )

        val client = getClient()
        if (!client.isLoggedIn()) {
            return newHomePageResponse(HomePageList(request.name, emptyList(), isHorizontalImages = true), hasNext = false)
        }

        val offsetId = if (page <= 1) 0 else (pageOffsets["$data:${page - 1}"] ?: 0)
        if (page > 1 && offsetId == 0) {
            return newHomePageResponse(HomePageList(request.name, emptyList(), isHorizontalImages = true), hasNext = false)
        }

        val videos = withContext(Dispatchers.IO) {
            client.listChatVideos(chat = chat, query = "", offsetId = offsetId, limit = PAGE_SIZE)
        }

        val nextOffset = videos.minOfOrNull { it.msgId } ?: 0
        if (nextOffset > 0 && videos.size >= PAGE_SIZE) {
            pageOffsets["$data:$page"] = nextOffset
        } else {
            pageOffsets.remove("$data:$page")
        }

        val cards = videos.map { toSearchResponse(it, chat.title) }
        return newHomePageResponse(
            list = HomePageList(request.name, cards, isHorizontalImages = true),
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

        val results = ArrayList<SearchResponse>()
        withContext(Dispatchers.IO) {
            for (chat in selected) {
                val hits = runCatching {
                    client.listChatVideos(chat = chat, query = q, offsetId = 0, limit = 15)
                }.getOrDefault(emptyList())
                for (item in hits) {
                    results.add(toSearchResponse(item, chat.title))
                }
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse? {
        val item = resolveItemFromUrl(url) ?: return null
        val itemKey = itemCacheKey(item)
        itemCache[itemKey] = item

        val chatTitle = prefs.loadSelectedChats()
            .firstOrNull { it.kind == item.chatKind && it.id == item.chatId }
            ?.title
            ?: "Telegram"

        val details = buildString {
            append("Chat: ").append(chatTitle)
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
                append("\n\n").append(item.caption.trim())
            }
        }

        val tags = buildList {
            add("Telegram")
            add(chatTitle)
            val ext = item.fileName.substringAfterLast('.', "").uppercase(Locale.ROOT)
            if (ext.isNotBlank() && ext.length <= 5) add(ext)
            if (item.height >= 2160) add("4K") else if (item.height >= 1080) add("1080p") else if (item.height >= 720) add("720p")
        }

        val poster = posterDataUriFor(item, fetchMediumThumb = true)
        val streamUrl = TelegramStreamInterceptor.buildStreamUrl(
            itemKey = itemKey,
            safeFileName = item.fileName.ifBlank { "${item.docId}.mp4" },
        )

        return newMovieLoadResponse(
            name = item.bestTitle,
            url = url,
            type = TvType.Movie,
            dataUrl = streamUrl,
        ) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = details
            this.tags = tags
            this.year = TMPlayerFormatting.extractYear(item.bestTitle + " " + item.fileName)
            if (item.durationSec >= 60.0) {
                this.duration = (item.durationSec / 60.0).toInt()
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
            // Best-effort refresh if the session cache was cleared between load() and play()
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

    private fun toSearchResponse(item: TelegramVideoItem, chatTitle: String): SearchResponse {
        val key = itemCacheKey(item)
        itemCache[key] = item
        val url = buildItemUrl(item, chatTitle)
        val poster = posterDataUriFor(item, fetchMediumThumb = false)
        return newMovieSearchResponse(
            name = item.bestTitle,
            url = url,
            type = TvType.Movie,
        ) {
            this.posterUrl = poster
            this.quality = inferSearchQuality(item.height, item.fileName)
            this.year = TMPlayerFormatting.extractYear(item.bestTitle + " " + item.fileName)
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
                // Refresh from Telegram so we have a live file_reference & doc details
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
