package com.lelouch.tmplayer

import com.lelouch.tmplayer.mtproto.TelegramChat
import com.lelouch.tmplayer.mtproto.TelegramClient
import com.lelouch.tmplayer.mtproto.TelegramRpcException
import com.lelouch.tmplayer.mtproto.TelegramVideoItem
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

internal data class ByteRange(val start: Long, val endInclusive: Long) {
    val length: Long get() = endInclusive - start + 1L
}

/**
 * OkHttp [Interceptor] returned from `MainAPI.getVideoInterceptor(extractorLink)` that serves
 * HTTP 206 byte ranges directly from Telegram's MTProto `upload.getFile` API.
 *
 * Works identically on:
 * - Android CloudStream (ExoPlayer OkHttpDataSource), and
 * - CloudStream Desktop (CS3D RangeProxy -> WorkerInterceptors inside the Windows AppContainer sandbox),
 * with instant seeking and zero local HTTP servers or native libraries.
 */
internal class TelegramStreamInterceptor(
    private val clientProvider: () -> TelegramClient,
    private val itemLookup: (String) -> TelegramVideoItem?,
    private val itemUpdater: (String, TelegramVideoItem) -> Unit,
) : Interceptor {

    private val chunkCache: MutableMap<String, ByteArray> =
        Collections.synchronizedMap(object : LinkedHashMap<String, ByteArray>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
                size > MAX_CACHED_CHUNKS
        })

    private val refreshLocks = ConcurrentHashMap<String, Any>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url.toString()
        if (!url.startsWith(STREAM_URL_PREFIX)) {
            return chain.proceed(request)
        }

        val itemKey = extractItemKey(url)
            ?: return errorResponse(request, 404, "Missing Telegram stream key")
        val item = itemLookup(itemKey)
            ?: return errorResponse(request, 404, "Telegram video not found in session cache")

        val totalSize = item.size
        if (totalSize <= 0L) {
            return errorResponse(request, 404, "Empty Telegram video")
        }

        val rangeHeader = request.header("Range")
        val parsedRange = if (!rangeHeader.isNullOrBlank()) {
            parseHttpRange(rangeHeader, totalSize)
                ?: return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(416)
                    .message("Range Not Satisfiable")
                    .header("Content-Range", "bytes */$totalSize")
                    .body(Buffer().asResponseBody(null, 0L))
                    .build()
        } else {
            null
        }

        val isHead = request.method.equals("HEAD", ignoreCase = true)
        val range = parsedRange ?: ByteRange(0L, totalSize - 1L)
        val contentType = normalizeVideoMime(item.mimeType, item.fileName)
        val statusCode = if (parsedRange != null) 206 else 200
        val statusMessage = if (parsedRange != null) "Partial Content" else "OK"

        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(statusCode)
            .message(statusMessage)
            .header("Accept-Ranges", "bytes")
            .header("Content-Type", contentType)
            .header("Content-Length", range.length.toString())
        if (parsedRange != null) {
            builder.header("Content-Range", "bytes ${range.start}-${range.endInclusive}/$totalSize")
        }

        if (isHead) {
            return builder.body(Buffer().asResponseBody(contentType.toMediaTypeOrNull(), 0L)).build()
        }

        val source = TelegramRangeSource(
            itemKey = itemKey,
            initialItem = item,
            startOffset = range.start,
            endInclusive = range.endInclusive,
        )
        return builder
            .body(source.buffer().asResponseBody(contentType.toMediaTypeOrNull(), range.length))
            .build()
    }

    private inner class TelegramRangeSource(
        private val itemKey: String,
        initialItem: TelegramVideoItem,
        startOffset: Long,
        private val endInclusive: Long,
    ) : Source {
        private var currentItem: TelegramVideoItem = initialItem
        private var cursor: Long = startOffset
        private var closed: Boolean = false

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (closed || byteCount <= 0L) return -1L
            if (cursor > endInclusive) return -1L

            val alignedOffset = (cursor / CHUNK_SIZE) * CHUNK_SIZE
            val chunk = fetchAlignedChunk(alignedOffset)
            if (chunk.isEmpty()) return -1L

            val offsetInChunk = (cursor - alignedOffset).toInt()
            if (offsetInChunk >= chunk.size) return -1L

            val remainingInRange = endInclusive - cursor + 1L
            val availableInChunk = (chunk.size - offsetInChunk).toLong()
            val toCopy = minOf(byteCount, remainingInRange, availableInChunk).toInt()
            if (toCopy <= 0) return -1L

            sink.write(chunk, offsetInChunk, toCopy)
            cursor += toCopy.toLong()
            return toCopy.toLong()
        }

        private fun fetchAlignedChunk(alignedOffset: Long): ByteArray {
            val cacheKey = "${currentItem.docId}:$alignedOffset"
            chunkCache[cacheKey]?.let { return it }

            val client = clientProvider()
            val bytes = try {
                client.downloadFileChunk(
                    dcId = currentItem.dcId,
                    docId = currentItem.docId,
                    accessHash = currentItem.docAccessHash,
                    fileReference = currentItem.fileReference,
                    offset = alignedOffset,
                    limit = CHUNK_SIZE.toInt(),
                )
            } catch (e: TelegramRpcException) {
                if (e.errorMessage.startsWith("FILE_REFERENCE_")) {
                    val refreshed = refreshFileReference()
                        ?: throw IOException("Telegram file reference expired and could not be refreshed", e)
                    currentItem = refreshed
                    client.downloadFileChunk(
                        dcId = refreshed.dcId,
                        docId = refreshed.docId,
                        accessHash = refreshed.docAccessHash,
                        fileReference = refreshed.fileReference,
                        offset = alignedOffset,
                        limit = CHUNK_SIZE.toInt(),
                    )
                } else {
                    throw e
                }
            }

            if (bytes.isNotEmpty()) {
                chunkCache[cacheKey] = bytes
            }
            return bytes
        }

        private fun refreshFileReference(): TelegramVideoItem? {
            val lock = synchronized(refreshLocks) {
                refreshLocks[itemKey] ?: Any().also { refreshLocks[itemKey] = it }
            }
            synchronized(lock) {
                val latest = itemLookup(itemKey)
                if (latest != null && !latest.fileReference.contentEquals(currentItem.fileReference)) {
                    return latest
                }
                val chat = TelegramChat(
                    kind = currentItem.chatKind,
                    id = currentItem.chatId,
                    accessHash = currentItem.chatAccessHash,
                    title = "",
                )
                val fresh = clientProvider().refreshMessageVideo(chat, currentItem.msgId) ?: return null
                itemUpdater(itemKey, fresh)
                return fresh
            }
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() {
            closed = true
        }
    }

    private fun errorResponse(request: okhttp3.Request, code: Int, message: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(message)
            .body(Buffer().writeUtf8(message).asResponseBody("text/plain".toMediaTypeOrNull(), message.length.toLong()))
            .build()

    companion object {
        const val STREAM_URL_PREFIX = "https://core.telegram.org/tmplayer/stream/"
        const val CHUNK_SIZE: Long = 512L * 1024L // 512 KB — optimal aligned Telegram upload.getFile size
        private const val MAX_CACHED_CHUNKS = 20 // ~10 MB LRU read cache

        fun buildStreamUrl(itemKey: String, safeFileName: String): String {
            val clean = safeFileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "video.mp4" }
            return "$STREAM_URL_PREFIX$itemKey/$clean"
        }

        fun extractItemKey(url: String): String? {
            if (!url.startsWith(STREAM_URL_PREFIX)) return null
            val rest = url.removePrefix(STREAM_URL_PREFIX)
            val key = rest.substringBefore('/')
            return key.takeIf { it.isNotBlank() }
        }

        fun parseHttpRange(header: String, totalSize: Long): ByteRange? {
            if (totalSize <= 0L) return null
            val trimmed = header.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
            val spec = trimmed.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val startStr = spec.substring(0, dash).trim()
            val endStr = spec.substring(dash + 1).trim()

            return if (startStr.isEmpty()) {
                val suffix = endStr.toLongOrNull() ?: return null
                if (suffix <= 0L) return null
                val start = maxOf(0L, totalSize - suffix)
                ByteRange(start, totalSize - 1L)
            } else {
                val start = startStr.toLongOrNull() ?: return null
                if (start < 0L || start >= totalSize) return null
                val end = if (endStr.isEmpty()) {
                    totalSize - 1L
                } else {
                    val parsedEnd = endStr.toLongOrNull() ?: return null
                    if (parsedEnd < start) return null
                    minOf(parsedEnd, totalSize - 1L)
                }
                ByteRange(start, end)
            }
        }

        fun normalizeVideoMime(rawMime: String, fileName: String): String {
            if (rawMime.startsWith("video/", ignoreCase = true)) return rawMime
            return when (fileName.substringAfterLast('.', "").lowercase()) {
                "mkv" -> "video/x-matroska"
                "mp4", "m4v" -> "video/mp4"
                "webm" -> "video/webm"
                "avi" -> "video/x-msvideo"
                "mov" -> "video/quicktime"
                "ts", "m2ts" -> "video/mp2t"
                "flv" -> "video/x-flv"
                else -> "video/mp4"
            }
        }
    }
}
