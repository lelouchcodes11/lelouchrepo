package com.lelouch.tmplayer.mtproto

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal data class TelegramUser(
    val id: Long,
    val firstName: String,
    val lastName: String,
    val username: String?,
    val phone: String?,
) {
    val displayName: String
        get() = listOf(firstName, lastName).filter { it.isNotBlank() }.joinToString(" ").ifBlank {
            username?.let { "@$it" } ?: "User #$id"
        }
}

internal enum class PeerKind(val code: String) {
    SELF("self"),
    USER("user"),
    CHAT("chat"),
    CHANNEL("channel");

    companion object {
        fun fromCode(code: String): PeerKind = entries.firstOrNull { it.code == code } ?: CHANNEL
    }
}

internal data class TelegramChat(
    val kind: PeerKind,
    val id: Long,
    val accessHash: Long,
    val title: String,
    val username: String? = null,
    val typeLabel: String = "",
) {
    val storageKey: String get() = "${kind.code}:$id:$accessHash"
}

internal data class TelegramVideoItem(
    val chatKind: PeerKind,
    val chatId: Long,
    val chatAccessHash: Long,
    val msgId: Int,
    val docId: Long,
    val docAccessHash: Long,
    val fileReference: ByteArray,
    val dcId: Int,
    val size: Long,
    val mimeType: String,
    val fileName: String,
    val caption: String,
    val durationSec: Double,
    val width: Int,
    val height: Int,
    val dateSec: Int,
    val strippedThumb: ByteArray?,
    val preferredThumbType: String?,
) {
    val bestTitle: String
        get() {
            val fromFile = fileName.trim()
            val fromCaption = caption.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val raw = when {
                fromCaption.length in 2..120 && !fromCaption.startsWith("http", true) -> fromCaption
                fromFile.isNotBlank() -> cleanFileName(fromFile)
                else -> "Video #$msgId"
            }
            return raw.take(140)
        }

    companion object {
        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "avi", "mov", "webm", "m4v", "ts", "m2ts", "flv", "wmv", "3gp", "ogv", "mpg", "mpeg",
        )

        fun isVideoDocument(mimeType: String, fileName: String, hasVideoAttr: Boolean): Boolean {
            if (hasVideoAttr) return true
            if (mimeType.startsWith("video/", ignoreCase = true)) return true
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return ext in VIDEO_EXTENSIONS
        }

        fun cleanFileName(name: String): String {
            val noExt = name.replace(Regex("\\.(mp4|mkv|avi|mov|webm|m4v|ts|m2ts|flv|wmv|3gp)$", RegexOption.IGNORE_CASE), "")
            return noExt.replace('.', ' ').replace('_', ' ').replace(Regex("\\s+"), " ").trim()
        }
    }
}

internal sealed class QrLoginState {
    data class Token(val loginUrl: String, val expiresAtSec: Int) : QrLoginState()
    data class Authorized(val user: TelegramUser) : QrLoginState()
    data class NeedPassword(val hint: String?) : QrLoginState()
}

internal sealed class PhoneAuthResult {
    data class Authorized(val user: TelegramUser) : PhoneAuthResult()
    data class NeedPassword(val hint: String?) : PhoneAuthResult()
}

internal interface TelegramSessionStore {
    fun loadHomeDc(): Int
    fun saveHomeDc(dcId: Int)
    fun loadDcAuth(dcId: Int): DcAuthState?
    fun saveDcAuth(state: DcAuthState)
    fun clearAllAuth()
    fun apiId(): Int
    fun apiHash(): String
    fun loadUserSummary(): String?
    fun saveUserSummary(summary: String?)
}

/**
 * High-level Telegram MTProto 2.0 client built on Layer 237:
 * - Multi-DC connection pool with automatic DC migration (PHONE/USER/NETWORK/FILE_MIGRATE_X)
 * - QR Code login (`auth.exportLoginToken`), Phone + OTP login (`auth.sendCode` / `auth.signIn`),
 *   and 2FA Cloud Password SRP (`account.getPassword` / `auth.checkPassword`)
 * - Dialog listing (`messages.getDialogs`), video + MKV document search (`messages.search`),
 *   file_reference refresh (`messages.getMessages` / `channels.getMessages`), and chunked
 *   streaming (`upload.getFile` + CDN redirect AES-CTR decryption).
 */
internal class TelegramClient(private val store: TelegramSessionStore) {
    private val sessions = ConcurrentHashMap<Int, MtSession>()
    private val dcTransferLock = Any()

    @Volatile
    private var homeDcId: Int = store.loadHomeDc().coerceIn(1, 5)

    fun isLoggedIn(): Boolean {
        val state = store.loadDcAuth(homeDcId)
        return state != null && state.authorized
    }

    fun homeDc(): Int = homeDcId

    private val sessionsLock = Any()

    private fun sessionFor(dcId: Int): MtSession {
        sessions[dcId]?.let { return it }
        return synchronized(sessionsLock) {
            sessions[dcId] ?: run {
                val saved = store.loadDcAuth(dcId)
                val created = MtSession(
                    dcId = dcId,
                    apiIdProvider = { requireApiCredentials().first },
                    initialAuth = saved,
                    onAuthUpdated = { updated -> store.saveDcAuth(updated) },
                )
                sessions[dcId] = created
                created
            }
        }
    }

    fun requireApiCredentials(): Pair<Int, String> {
        val id = store.apiId()
        val hash = store.apiHash().trim()
        if (id <= 0 || hash.length < 16) {
            throw IOException(
                "Telegram API credentials are not configured in this build. " +
                    "Set TG_API_ID and TG_API_HASH in local.properties (or Settings -> API Override).",
            )
        }
        return id to hash
    }

    private fun invokeOnHomeDc(buildQuery: () -> ByteArray): ByteArray {
        var currentDc = homeDcId
        for (hop in 0 until 4) {
            try {
                return sessionFor(currentDc).invoke(buildQuery())
            } catch (e: TelegramRpcException) {
                val targetDc = e.migrationDc()
                if (targetDc != null && targetDc in 1..5 && targetDc != currentDc) {
                    currentDc = targetDc
                    homeDcId = targetDc
                    store.saveHomeDc(targetDc)
                    continue
                }
                val flood = e.floodWaitSeconds()
                if (flood != null && flood in 1..15) {
                    Thread.sleep(flood * 1000L)
                    continue
                }
                throw e
            }
        }
        throw IOException("Too many DC migrations")
    }

    // ---- Authentication: QR Code (TMPlayer style) ----

    fun exportQrLoginToken(): QrLoginState {
        val (apiId, apiHash) = requireApiCredentials()
        val resp = try {
            invokeOnHomeDc {
                TlWriter(96)
                    .writeInt(TlIds.AUTH_EXPORT_LOGIN_TOKEN)
                    .writeInt(apiId)
                    .writeString(apiHash)
                    .writeInt(TlIds.VECTOR)
                    .writeInt(0) // except_ids
                    .toByteArray()
            }
        } catch (e: TelegramRpcException) {
            if (e.errorMessage == "SESSION_PASSWORD_NEEDED") {
                return QrLoginState.NeedPassword(runCatching { fetchPasswordHint() }.getOrNull())
            }
            throw e
        }

        val r = TlReader(resp)
        return when (val cid = r.readInt()) {
            TlIds.AUTH_LOGIN_TOKEN -> {
                val expires = r.readInt()
                val token = r.readBytes()
                val encoded = MtCrypto.base64Encode(token, urlSafeNoPad = true)
                QrLoginState.Token("tg://login?token=$encoded", expires)
            }
            TlIds.AUTH_LOGIN_TOKEN_MIGRATE_TO -> {
                val targetDc = r.readInt()
                val token = r.readBytes()
                homeDcId = targetDc
                store.saveHomeDc(targetDc)
                importQrLoginToken(targetDc, token)
            }
            TlIds.AUTH_LOGIN_TOKEN_SUCCESS -> {
                val user = parseAuthorization(r)
                finalizeLogin(homeDcId, user)
                QrLoginState.Authorized(user)
            }
            else -> throw IOException("Unexpected login token response: 0x${cid.toUInt().toString(16)}")
        }
    }

    private fun importQrLoginToken(targetDc: Int, token: ByteArray): QrLoginState {
        val resp = try {
            sessionFor(targetDc).invoke(
                TlWriter(64)
                    .writeInt(TlIds.AUTH_IMPORT_LOGIN_TOKEN)
                    .writeBytes(token)
                    .toByteArray(),
            )
        } catch (e: TelegramRpcException) {
            if (e.errorMessage == "SESSION_PASSWORD_NEEDED") {
                return QrLoginState.NeedPassword(runCatching { fetchPasswordHint() }.getOrNull())
            }
            throw e
        }
        val r = TlReader(resp)
        return when (val cid = r.readInt()) {
            TlIds.AUTH_LOGIN_TOKEN_SUCCESS -> {
                val user = parseAuthorization(r)
                finalizeLogin(targetDc, user)
                QrLoginState.Authorized(user)
            }
            TlIds.AUTH_LOGIN_TOKEN -> {
                val expires = r.readInt()
                val t = r.readBytes()
                QrLoginState.Token("tg://login?token=${MtCrypto.base64Encode(t, urlSafeNoPad = true)}", expires)
            }
            else -> throw IOException("Unexpected importLoginToken response: 0x${cid.toUInt().toString(16)}")
        }
    }

    // ---- Authentication: Phone + OTP + 2FA Cloud Password ----

    fun sendPhoneCode(phoneNumber: String): String {
        val (apiId, apiHash) = requireApiCredentials()
        val resp = invokeOnHomeDc {
            TlWriter(128)
                .writeInt(TlIds.AUTH_SEND_CODE)
                .writeString(phoneNumber.trim())
                .writeInt(apiId)
                .writeString(apiHash)
                .writeInt(TlIds.CODE_SETTINGS)
                .writeInt(0) // flags
                .toByteArray()
        }
        val r = TlReader(resp)
        return when (val cid = r.readInt()) {
            TlIds.AUTH_SENT_CODE -> {
                r.readInt() // flags
                TlSkipTable.skipObject(r) // type: auth.SentCodeType
                r.readString() // phone_code_hash
            }
            TlIds.AUTH_SENT_CODE_SUCCESS -> {
                val user = parseAuthorization(r)
                finalizeLogin(homeDcId, user)
                ""
            }
            else -> throw IOException("Unexpected auth.sendCode reply: 0x${cid.toUInt().toString(16)}")
        }
    }

    fun signInWithCode(phoneNumber: String, phoneCodeHash: String, code: String): PhoneAuthResult {
        val resp = try {
            invokeOnHomeDc {
                TlWriter(128)
                    .writeInt(TlIds.AUTH_SIGN_IN)
                    .writeInt(1) // flags: bit 0 = phone_code
                    .writeString(phoneNumber.trim())
                    .writeString(phoneCodeHash)
                    .writeString(code.trim())
                    .toByteArray()
            }
        } catch (e: TelegramRpcException) {
            if (e.errorMessage == "SESSION_PASSWORD_NEEDED") {
                return PhoneAuthResult.NeedPassword(runCatching { fetchPasswordHint() }.getOrNull())
            }
            throw e
        }
        val user = parseAuthorization(TlReader(resp))
        finalizeLogin(homeDcId, user)
        return PhoneAuthResult.Authorized(user)
    }

    private data class AccountPasswordInfo(
        val srpId: Long,
        val srpB: ByteArray,
        val salt1: ByteArray,
        val salt2: ByteArray,
        val g: Int,
        val p: ByteArray,
        val hint: String?,
    )

    private fun fetchPasswordInfo(): AccountPasswordInfo {
        val resp = invokeOnHomeDc { TlWriter(8).writeInt(TlIds.ACCOUNT_GET_PASSWORD).toByteArray() }
        val r = TlReader(resp)
        val cid = r.readInt()
        if (cid != TlIds.ACCOUNT_PASSWORD) {
            throw IOException("Unexpected account.getPassword reply: 0x${cid.toUInt().toString(16)}")
        }
        val flags = r.readInt()
        if ((flags and (1 shl 2)) == 0) {
            throw IOException("Account does not have a 2FA password configured")
        }
        val algoCid = r.readInt()
        if (algoCid != TlIds.PASSWORD_KDF_ALGO_SRP) {
            throw IOException("Unsupported 2FA password KDF algo: 0x${algoCid.toUInt().toString(16)}")
        }
        val salt1 = r.readBytes()
        val salt2 = r.readBytes()
        val g = r.readInt()
        val p = r.readBytes()
        val srpB = r.readBytes()
        val srpId = r.readLong()
        val hint = if ((flags and (1 shl 3)) != 0) r.readString() else null
        return AccountPasswordInfo(srpId, srpB, salt1, salt2, g, p, hint)
    }

    fun fetchPasswordHint(): String? = fetchPasswordInfo().hint

    fun signInWith2FaPassword(password: String): TelegramUser {
        val info = fetchPasswordInfo()
        val srp = MtCrypto.computeSrpCheck(
            password = password,
            srpId = info.srpId,
            srpBBytes = info.srpB,
            salt1 = info.salt1,
            salt2 = info.salt2,
            gInt = info.g,
            pBytes = info.p,
        )
        val resp = invokeOnHomeDc {
            TlWriter(560)
                .writeInt(TlIds.AUTH_CHECK_PASSWORD)
                .writeInt(TlIds.INPUT_CHECK_PASSWORD_SRP)
                .writeLong(srp.srpId)
                .writeBytes(srp.aBytes)
                .writeBytes(srp.m1Bytes)
                .toByteArray()
        }
        val user = parseAuthorization(TlReader(resp))
        finalizeLogin(homeDcId, user)
        return user
    }

    fun getMe(): TelegramUser? {
        if (!isLoggedIn()) return null
        val resp = invokeOnHomeDc {
            TlWriter(24)
                .writeInt(TlIds.USERS_GET_USERS)
                .writeInt(TlIds.VECTOR)
                .writeInt(1)
                .writeInt(TlIds.INPUT_USER_SELF)
                .toByteArray()
        }
        val r = TlReader(resp)
        val vec = r.readInt()
        if (vec != TlIds.VECTOR) return null
        val count = r.readInt()
        if (count <= 0) return null
        val user = parseUser(r)
        if (user != null) {
            store.saveUserSummary(user.displayName + (user.username?.let { " (@$it)" } ?: ""))
        }
        return user
    }

    fun logOut() {
        runCatching {
            if (isLoggedIn()) {
                invokeOnHomeDc { TlWriter(8).writeInt(TlIds.AUTH_LOG_OUT).toByteArray() }
            }
        }
        sessions.values.forEach { it.resetAuth() }
        sessions.clear()
        store.clearAllAuth()
        store.saveUserSummary(null)
    }

    private fun finalizeLogin(dcId: Int, user: TelegramUser) {
        homeDcId = dcId
        store.saveHomeDc(dcId)
        sessionFor(dcId).markAuthorized(true)
        store.saveUserSummary(user.displayName + (user.username?.let { " (@$it)" } ?: ""))
    }

    // ---- Chats / Dialogs ----

    fun getDialogs(limit: Int = 100): List<TelegramChat> {
        val resp = invokeOnHomeDc {
            TlWriter(64)
                .writeInt(TlIds.MESSAGES_GET_DIALOGS)
                .writeInt(0) // flags
                .writeInt(0) // offset_date
                .writeInt(0) // offset_id
                .writeInt(TlIds.INPUT_PEER_EMPTY)
                .writeInt(limit.coerceIn(1, 100))
                .writeLong(0L) // hash
                .toByteArray()
        }
        val r = TlReader(resp)
        val cid = r.readInt()
        val flags: Int
        when (cid) {
            TlIds.MESSAGES_DIALOGS -> {
                flags = r.readInt()
            }
            TlIds.MESSAGES_DIALOGS_SLICE -> {
                flags = r.readInt()
                r.readInt() // count
            }
            TlIds.MESSAGES_DIALOGS_NOT_MODIFIED -> return emptyList()
            else -> throw IOException("Unexpected getDialogs response: 0x${cid.toUInt().toString(16)}")
        }
        if ((flags and 1) != 0) {
            TlSkipTable.skipVectorOfObjects(r) // topics
        }

        // dialogs: Vector<Dialog>
        val dialogPeers = ArrayList<Pair<PeerKind, Long>>()
        readVector(r) {
            when (val dCid = r.readInt()) {
                TlIds.DIALOG -> {
                    val dFlags = r.readInt()
                    val peer = parsePeer(r)
                    r.readInt() // top_message
                    r.readInt() // read_inbox_max_id
                    r.readInt() // read_outbox_max_id
                    r.readInt() // unread_count
                    r.readInt() // unread_mentions_count
                    r.readInt() // unread_reactions_count
                    r.readInt() // unread_poll_votes_count
                    TlSkipTable.skipObject(r) // notify_settings
                    if ((dFlags and (1 shl 0)) != 0) r.readInt() // pts
                    if ((dFlags and (1 shl 1)) != 0) TlSkipTable.skipObject(r) // draft
                    if ((dFlags and (1 shl 4)) != 0) r.readInt() // folder_id
                    if ((dFlags and (1 shl 5)) != 0) r.readInt() // ttl_period
                    dialogPeers.add(peer)
                }
                else -> TlSkipTable.skipConstructor(dCid, r)
            }
        }

        // messages: Vector<Message> (skip)
        TlSkipTable.skipVectorOfObjects(r)

        // chats: Vector<Chat>
        val chatsMap = HashMap<Pair<PeerKind, Long>, TelegramChat>()
        readVector(r) {
            val chat = parseChatOrChannel(r)
            if (chat != null) chatsMap[chat.kind to chat.id] = chat
        }

        // users: Vector<User>
        val usersMap = HashMap<Long, Pair<TelegramChat, Boolean>>()
        readVector(r) {
            val parsed = parseUserAsChat(r)
            if (parsed != null) usersMap[parsed.first.id] = parsed
        }

        val ordered = ArrayList<TelegramChat>(dialogPeers.size)
        val seen = HashSet<String>()
        for ((kind, id) in dialogPeers) {
            val chat = when (kind) {
                PeerKind.USER -> {
                    val entry = usersMap[id] ?: continue
                    if (entry.second) {
                        entry.first.copy(kind = PeerKind.SELF, title = "Saved Messages", typeLabel = "Saved")
                    } else {
                        entry.first
                    }
                }
                PeerKind.CHAT, PeerKind.CHANNEL -> chatsMap[kind to id] ?: continue
                PeerKind.SELF -> continue
            }
            if (seen.add(chat.storageKey)) {
                ordered.add(chat)
            }
        }
        return ordered
    }

    // ---- Videos in Chat & Search ----

    fun listChatVideos(
        chat: TelegramChat,
        query: String = "",
        offsetId: Int = 0,
        limit: Int = 30,
    ): List<TelegramVideoItem> {
        val byMsgId = LinkedHashMap<Int, TelegramVideoItem>()
        var firstErr: Throwable? = null

        // 1. Native Telegram videos (MP4/streaming videos)
        runCatching {
            searchMessagesWithFilter(chat, query, TlIds.FILTER_VIDEO, offsetId, limit)
        }.onSuccess { videos ->
            for (v in videos) byMsgId[v.msgId] = v
        }.onFailure { firstErr = it }

        // 2. Document-uploaded videos (MKV, AVI, large MP4 files in channels/groups)
        runCatching {
            searchMessagesWithFilter(chat, query, TlIds.FILTER_DOCUMENT, offsetId, limit)
        }.onSuccess { docs ->
            for (v in docs) {
                if (!byMsgId.containsKey(v.msgId)) byMsgId[v.msgId] = v
            }
        }.onFailure { if (firstErr == null) firstErr = it }

        // 3. Fallback to recent chat history if server search returned nothing on an unfiltered browse
        if (byMsgId.isEmpty() && query.isBlank()) {
            runCatching {
                fetchHistoryVideos(chat, offsetId, minOf(limit * 2, 50))
            }.onSuccess { hist ->
                for (v in hist) byMsgId[v.msgId] = v
            }.onFailure { if (firstErr == null) firstErr = it }
        }

        if (byMsgId.isEmpty() && firstErr != null) {
            throw firstErr!!
        }

        return byMsgId.values.sortedByDescending { it.msgId }.take(limit)
    }

    private fun fetchHistoryVideos(
        chat: TelegramChat,
        offsetId: Int,
        limit: Int,
    ): List<TelegramVideoItem> {
        val resp = invokeOnHomeDc {
            val w = TlWriter(96).writeInt(TlIds.MESSAGES_GET_HISTORY)
            writeInputPeer(w, chat)
            w.writeInt(offsetId) // offset_id
                .writeInt(0) // offset_date
                .writeInt(0) // add_offset
                .writeInt(limit.coerceIn(1, 50))
                .writeInt(0) // max_id
                .writeInt(0) // min_id
                .writeLong(0L) // hash
            w.toByteArray()
        }
        return parseMessagesResponse(resp, chat)
    }

    private fun searchMessagesWithFilter(
        chat: TelegramChat,
        query: String,
        filterCid: Int,
        offsetId: Int,
        limit: Int,
    ): List<TelegramVideoItem> {
        val resp = invokeOnHomeDc {
            val w = TlWriter(128)
                .writeInt(TlIds.MESSAGES_SEARCH)
                .writeInt(0) // flags
            writeInputPeer(w, chat)
            w.writeString(query)
                .writeInt(filterCid)
                .writeInt(0) // min_date
                .writeInt(0) // max_date
                .writeInt(offsetId) // offset_id
                .writeInt(0) // add_offset
                .writeInt(limit.coerceIn(1, 50))
                .writeInt(0) // max_id
                .writeInt(0) // min_id
                .writeLong(0L) // hash
            w.toByteArray()
        }
        return parseMessagesResponse(resp, chat)
    }

    /** Re-fetches a single message to refresh an expired Telegram `file_reference`. */
    fun refreshMessageVideo(chat: TelegramChat, msgId: Int): TelegramVideoItem? {
        val resp = invokeOnHomeDc {
            val w = TlWriter(64)
            if (chat.kind == PeerKind.CHANNEL) {
                w.writeInt(TlIds.CHANNELS_GET_MESSAGES)
                    .writeInt(TlIds.INPUT_CHANNEL)
                    .writeLong(chat.id)
                    .writeLong(chat.accessHash)
            } else {
                w.writeInt(TlIds.MESSAGES_GET_MESSAGES)
            }
            w.writeInt(TlIds.VECTOR)
                .writeInt(1)
                .writeInt(TlIds.INPUT_MESSAGE_ID)
                .writeInt(msgId)
            w.toByteArray()
        }
        return parseMessagesResponse(resp, chat).firstOrNull { it.msgId == msgId }
    }

    // ---- File Streaming (`upload.getFile`) ----

    /**
     * Fetches up to [limit] bytes starting at [offset] from Telegram's file servers.
     * Note: Telegram MTProto requires [offset] to be a multiple of 4096 bytes and
     * [limit] to be a power-of-2 multiple of 4096 (up to 1MB; 512KB recommended).
     */
    fun downloadFileChunk(
        dcId: Int,
        docId: Long,
        accessHash: Long,
        fileReference: ByteArray,
        offset: Long,
        limit: Int = 524_288,
        thumbSize: String = "",
    ): ByteArray {
        var targetDc = dcId.coerceIn(1, 5)
        for (hop in 0 until 4) {
            ensureDcAuthorized(targetDc)
            val resp = try {
                sessionFor(targetDc).invoke(
                    TlWriter(128)
                        .writeInt(TlIds.UPLOAD_GET_FILE)
                        .writeInt(1) // flags: bit 0 = precise (allows 4096-aligned offsets & limits)
                        .writeInt(TlIds.INPUT_DOCUMENT_FILE_LOCATION)
                        .writeLong(docId)
                        .writeLong(accessHash)
                        .writeBytes(fileReference)
                        .writeString(thumbSize)
                        .writeLong(offset)
                        .writeInt(limit)
                        .toByteArray(),
                )
            } catch (e: TelegramRpcException) {
                val mig = e.migrationDc()
                if (mig != null && mig in 1..5 && mig != targetDc) {
                    targetDc = mig
                    continue
                }
                val flood = e.floodWaitSeconds()
                if (flood != null && flood in 1..15) {
                    Thread.sleep(flood * 1000L)
                    continue
                }
                if (e.errorMessage == "AUTH_KEY_UNREGISTERED" && targetDc != homeDcId) {
                    sessionFor(targetDc).markAuthorized(false)
                    ensureDcAuthorized(targetDc)
                    continue
                }
                throw e
            }

            val r = TlReader(resp)
            return when (val cid = r.readInt()) {
                TlIds.UPLOAD_FILE -> {
                    TlSkipTable.skipObject(r) // type: storage.FileType
                    r.readInt() // mtime
                    r.readBytes()
                }
                TlIds.UPLOAD_FILE_CDN_REDIRECT -> {
                    val cdnDc = r.readInt()
                    val fileToken = r.readBytes()
                    val encKey = r.readBytes()
                    val encIv = r.readBytes()
                    TlSkipTable.skipVectorOfObjects(r) // file_hashes
                    downloadCdnChunk(cdnDc, fileToken, encKey, encIv, offset, limit)
                }
                else -> throw IOException("Unexpected upload.getFile response: 0x${cid.toUInt().toString(16)}")
            }
        }
        throw IOException("upload.getFile failed after DC retries")
    }

    private fun downloadCdnChunk(
        cdnDcId: Int,
        fileToken: ByteArray,
        encKey: ByteArray,
        encIv: ByteArray,
        offset: Long,
        limit: Int,
    ): ByteArray {
        val resp = sessionFor(cdnDcId).invoke(
            TlWriter(128)
                .writeInt(TlIds.UPLOAD_GET_CDN_FILE)
                .writeBytes(fileToken)
                .writeLong(offset)
                .writeInt(limit)
                .toByteArray(),
        )
        val r = TlReader(resp)
        val cid = r.readInt()
        if (cid != TlIds.UPLOAD_CDN_FILE) {
            throw IOException("Unexpected upload.getCdnFile response: 0x${cid.toUInt().toString(16)}")
        }
        val raw = r.readBytes()
        return MtCrypto.aesCtrDecrypt(encKey, encIv, offset, raw)
    }

    private fun ensureDcAuthorized(targetDc: Int) {
        if (targetDc == homeDcId) return
        val target = sessionFor(targetDc)
        if (target.isAuthorized()) return
        synchronized(dcTransferLock) {
            if (target.isAuthorized()) return
            val exported = invokeOnHomeDc {
                TlWriter(12)
                    .writeInt(TlIds.AUTH_EXPORT_AUTHORIZATION)
                    .writeInt(targetDc)
                    .toByteArray()
            }
            val r = TlReader(exported)
            val cid = r.readInt()
            if (cid != TlIds.AUTH_EXPORTED_AUTHORIZATION) {
                throw IOException("Unexpected exportAuthorization reply: 0x${cid.toUInt().toString(16)}")
            }
            val userId = r.readLong()
            val bytes = r.readBytes()

            target.invoke(
                TlWriter(bytes.size + 24)
                    .writeInt(TlIds.AUTH_IMPORT_AUTHORIZATION)
                    .writeLong(userId)
                    .writeBytes(bytes)
                    .toByteArray(),
            )
            target.markAuthorized(true)
        }
    }

    fun closeAll() {
        sessions.values.forEach { it.close() }
        sessions.clear()
    }

    // ---- TL Parsers (Layer 237 exact) ----

    private fun writeInputPeer(w: TlWriter, chat: TelegramChat) {
        when (chat.kind) {
            PeerKind.SELF -> w.writeInt(TlIds.INPUT_PEER_SELF)
            PeerKind.USER -> w.writeInt(TlIds.INPUT_PEER_USER).writeLong(chat.id).writeLong(chat.accessHash)
            PeerKind.CHAT -> w.writeInt(TlIds.INPUT_PEER_CHAT).writeLong(chat.id)
            PeerKind.CHANNEL -> w.writeInt(TlIds.INPUT_PEER_CHANNEL).writeLong(chat.id).writeLong(chat.accessHash)
        }
    }

    private fun parsePeer(r: TlReader): Pair<PeerKind, Long> = when (val cid = r.readInt()) {
        TlIds.PEER_USER -> PeerKind.USER to r.readLong()
        TlIds.PEER_CHAT -> PeerKind.CHAT to r.readLong()
        TlIds.PEER_CHANNEL -> PeerKind.CHANNEL to r.readLong()
        else -> throw IOException("Unknown Peer constructor: 0x${cid.toUInt().toString(16)}")
    }

    private fun parseAuthorization(r: TlReader): TelegramUser {
        return when (val cid = r.readInt()) {
            TlIds.AUTH_AUTHORIZATION -> {
                val flags = r.readInt()
                if ((flags and (1 shl 1)) != 0) r.readInt() // otherwise_relogin_days
                if ((flags and (1 shl 0)) != 0) r.readInt() // tmp_sessions
                if ((flags and (1 shl 2)) != 0) r.skipTlBytes() // future_auth_token
                parseUser(r) ?: TelegramUser(0L, "Telegram User", "", null, null)
            }
            TlIds.AUTH_AUTHORIZATION_SIGN_UP_REQUIRED -> {
                throw IOException("This phone number is not registered on Telegram. Please sign up in the official Telegram app first.")
            }
            else -> throw IOException("Unexpected auth.Authorization: 0x${cid.toUInt().toString(16)}")
        }
    }

    private fun parseUser(r: TlReader): TelegramUser? {
        return when (val cid = r.readInt()) {
            TlIds.USER_EMPTY -> {
                r.readLong()
                null
            }
            TlIds.USER -> {
                val flags = r.readInt()
                val flags2 = r.readInt()
                val id = r.readLong()
                if ((flags and (1 shl 0)) != 0) r.readLong() // access_hash
                val first = if ((flags and (1 shl 1)) != 0) r.readString() else ""
                val last = if ((flags and (1 shl 2)) != 0) r.readString() else ""
                val username = if ((flags and (1 shl 3)) != 0) r.readString() else null
                val phone = if ((flags and (1 shl 4)) != 0) r.readString() else null
                skipRemainingUserFields(r, flags, flags2)
                TelegramUser(id, first, last, username, phone)
            }
            else -> {
                TlSkipTable.skipConstructor(cid, r)
                null
            }
        }
    }

    private fun parseUserAsChat(r: TlReader): Pair<TelegramChat, Boolean>? {
        return when (val cid = r.readInt()) {
            TlIds.USER_EMPTY -> {
                r.readLong()
                null
            }
            TlIds.USER -> {
                val flags = r.readInt()
                val flags2 = r.readInt()
                val isSelf = (flags and (1 shl 10)) != 0
                val isBot = (flags and (1 shl 14)) != 0
                val id = r.readLong()
                val accessHash = if ((flags and (1 shl 0)) != 0) r.readLong() else 0L
                val first = if ((flags and (1 shl 1)) != 0) r.readString() else ""
                val last = if ((flags and (1 shl 2)) != 0) r.readString() else ""
                val username = if ((flags and (1 shl 3)) != 0) r.readString() else null
                if ((flags and (1 shl 4)) != 0) r.skipTlBytes() // phone
                skipRemainingUserFields(r, flags, flags2)
                val title = listOf(first, last).filter { it.isNotBlank() }.joinToString(" ").ifBlank {
                    username?.let { "@$it" } ?: "User $id"
                }
                val label = when {
                    isSelf -> "Saved"
                    isBot -> "Bot"
                    else -> "Private"
                }
                TelegramChat(PeerKind.USER, id, accessHash, title, username, label) to isSelf
            }
            else -> {
                TlSkipTable.skipConstructor(cid, r)
                null
            }
        }
    }

    private fun skipRemainingUserFields(r: TlReader, flags: Int, flags2: Int) {
        // Exact Layer 237 fields after `phone` in user#b1b8cc83
        if ((flags and (1 shl 5)) != 0) TlSkipTable.skipObject(r) // photo
        if ((flags and (1 shl 6)) != 0) TlSkipTable.skipObject(r) // status
        if ((flags and (1 shl 14)) != 0) r.readInt() // bot_info_version
        if ((flags and (1 shl 18)) != 0) TlSkipTable.skipVectorOfObjects(r) // restriction_reason
        if ((flags and (1 shl 19)) != 0) r.skipTlBytes() // bot_inline_placeholder
        if ((flags and (1 shl 22)) != 0) r.skipTlBytes() // lang_code
        if ((flags and (1 shl 30)) != 0) TlSkipTable.skipObject(r) // emoji_status
        if ((flags2 and (1 shl 0)) != 0) TlSkipTable.skipVectorOfObjects(r) // usernames
        if ((flags2 and (1 shl 5)) != 0) TlSkipTable.skipObject(r) // stories_max_id
        if ((flags2 and (1 shl 8)) != 0) TlSkipTable.skipObject(r) // color
        if ((flags2 and (1 shl 9)) != 0) TlSkipTable.skipObject(r) // profile_color
        if ((flags2 and (1 shl 12)) != 0) r.readInt() // bot_active_users
        if ((flags2 and (1 shl 14)) != 0) r.readLong() // bot_verification_icon
        if ((flags2 and (1 shl 15)) != 0) r.readLong() // send_paid_messages_stars
        if ((flags2 and (1 shl 21)) != 0) r.readLong() // linked_community_id
    }

    private fun parseChatOrChannel(r: TlReader): TelegramChat? {
        return when (val cid = r.readInt()) {
            TlIds.CHAT -> {
                val flags = r.readInt()
                val id = r.readLong()
                val title = r.readString()
                TlSkipTable.skipObject(r) // photo
                r.readInt() // participants_count
                r.readInt() // date
                r.readInt() // version
                if ((flags and (1 shl 6)) != 0) TlSkipTable.skipObject(r) // migrated_to
                if ((flags and (1 shl 14)) != 0) TlSkipTable.skipObject(r) // admin_rights
                if ((flags and (1 shl 18)) != 0) TlSkipTable.skipObject(r) // default_banned_rights
                TelegramChat(PeerKind.CHAT, id, 0L, title, null, "Group")
            }
            TlIds.CHANNEL -> {
                val flags = r.readInt()
                val flags2 = r.readInt()
                val isBroadcast = (flags and (1 shl 5)) != 0
                val id = r.readLong()
                val accessHash = if ((flags and (1 shl 13)) != 0) r.readLong() else 0L
                val title = r.readString()
                val username = if ((flags and (1 shl 6)) != 0) r.readString() else null
                TlSkipTable.skipObject(r) // photo
                r.readInt() // date
                if ((flags and (1 shl 9)) != 0) TlSkipTable.skipVectorOfObjects(r) // restriction_reason
                if ((flags and (1 shl 14)) != 0) TlSkipTable.skipObject(r) // admin_rights
                if ((flags and (1 shl 15)) != 0) TlSkipTable.skipObject(r) // banned_rights
                if ((flags and (1 shl 18)) != 0) TlSkipTable.skipObject(r) // default_banned_rights
                if ((flags and (1 shl 17)) != 0) r.readInt() // participants_count
                if ((flags2 and (1 shl 0)) != 0) TlSkipTable.skipVectorOfObjects(r) // usernames
                if ((flags2 and (1 shl 4)) != 0) TlSkipTable.skipObject(r) // stories_max_id
                if ((flags2 and (1 shl 7)) != 0) TlSkipTable.skipObject(r) // color
                if ((flags2 and (1 shl 8)) != 0) TlSkipTable.skipObject(r) // profile_color
                if ((flags2 and (1 shl 9)) != 0) TlSkipTable.skipObject(r) // emoji_status
                if ((flags2 and (1 shl 10)) != 0) r.readInt() // level
                if ((flags2 and (1 shl 11)) != 0) r.readInt() // subscription_until_date
                if ((flags2 and (1 shl 13)) != 0) r.readLong() // bot_verification_icon
                if ((flags2 and (1 shl 14)) != 0) r.readLong() // send_paid_messages_stars
                if ((flags2 and (1 shl 18)) != 0) r.readLong() // linked_monoforum_id
                if ((flags2 and (1 shl 20)) != 0) r.readLong() // linked_community_id
                if ((flags2 and (1 shl 22)) != 0) r.readInt() // pinned_msg_id
                TelegramChat(
                    kind = PeerKind.CHANNEL,
                    id = id,
                    accessHash = accessHash,
                    title = title,
                    username = username,
                    typeLabel = if (isBroadcast) "Channel" else "Supergroup",
                )
            }
            else -> {
                TlSkipTable.skipConstructor(cid, r)
                null
            }
        }
    }

    private fun parseMessagesResponse(resp: ByteArray, chat: TelegramChat): List<TelegramVideoItem> {
        val r = TlReader(resp)
        when (val cid = r.readInt()) {
            TlIds.MESSAGES_MESSAGES -> Unit
            TlIds.MESSAGES_MESSAGES_SLICE -> {
                val flags = r.readInt()
                r.readInt() // count
                if ((flags and (1 shl 0)) != 0) r.readInt() // next_rate
                if ((flags and (1 shl 2)) != 0) r.readInt() // offset_id_offset
                if ((flags and (1 shl 3)) != 0) TlSkipTable.skipObject(r) // search_flood
            }
            TlIds.MESSAGES_CHANNEL_MESSAGES -> {
                val flags = r.readInt()
                r.readInt() // pts
                r.readInt() // count
                if ((flags and (1 shl 2)) != 0) r.readInt() // offset_id_offset
            }
            TlIds.MESSAGES_NOT_MODIFIED -> return emptyList()
            else -> throw IOException("Unexpected messages response: 0x${cid.toUInt().toString(16)}")
        }
        val items = ArrayList<TelegramVideoItem>()
        readVector(r) {
            val item = parseMessageForVideo(r, chat)
            if (item != null) items.add(item)
        }
        return items
    }

    private fun parseMessageForVideo(r: TlReader, chat: TelegramChat): TelegramVideoItem? {
        return when (val cid = r.readInt()) {
            TlIds.MESSAGE -> {
                val flags = r.readInt()
                val flags2 = r.readInt()
                val msgId = r.readInt()
                if ((flags and (1 shl 8)) != 0) TlSkipTable.skipObject(r) // from_id
                if ((flags and (1 shl 29)) != 0) r.readInt() // from_boosts_applied
                if ((flags2 and (1 shl 12)) != 0) r.skipTlBytes() // from_rank
                TlSkipTable.skipObject(r) // peer_id
                if ((flags and (1 shl 28)) != 0) TlSkipTable.skipObject(r) // saved_peer_id
                if ((flags and (1 shl 2)) != 0) TlSkipTable.skipObject(r) // fwd_from
                if ((flags and (1 shl 11)) != 0) r.readLong() // via_bot_id
                if ((flags2 and (1 shl 0)) != 0) r.readLong() // via_business_bot_id
                if ((flags2 and (1 shl 19)) != 0) TlSkipTable.skipObject(r) // guestchat_via_from
                if ((flags and (1 shl 3)) != 0) TlSkipTable.skipObject(r) // reply_to
                val dateSec = r.readInt()
                val caption = r.readString()
                val videoItem = if ((flags and (1 shl 9)) != 0) {
                    parseMessageMediaForVideo(r, chat, msgId, dateSec, caption)
                } else {
                    null
                }
                // Skip remaining optional fields of message#7600b9d3 (Layer 237 exact!)
                if ((flags and (1 shl 6)) != 0) TlSkipTable.skipObject(r) // reply_markup
                if ((flags and (1 shl 7)) != 0) TlSkipTable.skipVectorOfObjects(r) // entities
                if ((flags and (1 shl 10)) != 0) r.readInt() // views
                if ((flags and (1 shl 10)) != 0) r.readInt() // forwards
                if ((flags and (1 shl 23)) != 0) TlSkipTable.skipObject(r) // replies
                if ((flags and (1 shl 15)) != 0) r.readInt() // edit_date
                if ((flags and (1 shl 16)) != 0) r.skipTlBytes() // post_author
                if ((flags and (1 shl 17)) != 0) r.readLong() // grouped_id
                if ((flags and (1 shl 20)) != 0) TlSkipTable.skipObject(r) // reactions
                if ((flags and (1 shl 22)) != 0) TlSkipTable.skipVectorOfObjects(r) // restriction_reason
                if ((flags and (1 shl 25)) != 0) r.readInt() // ttl_period
                if ((flags and (1 shl 30)) != 0) r.readInt() // quick_reply_shortcut_id
                if ((flags2 and (1 shl 2)) != 0) r.readLong() // effect
                if ((flags2 and (1 shl 3)) != 0) TlSkipTable.skipObject(r) // factcheck
                if ((flags2 and (1 shl 5)) != 0) r.readInt() // report_delivery_until_date
                if ((flags2 and (1 shl 6)) != 0) r.readLong() // paid_message_stars
                if ((flags2 and (1 shl 7)) != 0) TlSkipTable.skipObject(r) // suggested_post
                if ((flags2 and (1 shl 10)) != 0) r.readInt() // schedule_repeat_period
                if ((flags2 and (1 shl 11)) != 0) r.skipTlBytes() // summary_from_language
                if ((flags2 and (1 shl 13)) != 0) TlSkipTable.skipObject(r) // rich_message
                videoItem
            }
            else -> {
                TlSkipTable.skipConstructor(cid, r)
                null
            }
        }
    }

    private fun parseMessageMediaForVideo(
        r: TlReader,
        chat: TelegramChat,
        msgId: Int,
        dateSec: Int,
        caption: String,
    ): TelegramVideoItem? {
        return when (val cid = r.readInt()) {
            TlIds.MESSAGE_MEDIA_DOCUMENT -> {
                val flags = r.readInt()
                val doc = if ((flags and (1 shl 0)) != 0) parseDocument(r, chat, msgId, dateSec, caption) else null
                if ((flags and (1 shl 5)) != 0) TlSkipTable.skipVectorOfObjects(r) // alt_documents
                if ((flags and (1 shl 9)) != 0) TlSkipTable.skipObject(r) // video_cover
                if ((flags and (1 shl 10)) != 0) r.readInt() // video_timestamp
                if ((flags and (1 shl 2)) != 0) r.readInt() // ttl_seconds
                doc
            }
            else -> {
                TlSkipTable.skipConstructor(cid, r)
                null
            }
        }
    }

    private fun parseDocument(
        r: TlReader,
        chat: TelegramChat,
        msgId: Int,
        dateSec: Int,
        caption: String,
    ): TelegramVideoItem? {
        return when (val cid = r.readInt()) {
            TlIds.DOCUMENT_EMPTY -> {
                r.readLong()
                null
            }
            TlIds.DOCUMENT -> {
                val flags = r.readInt()
                val docId = r.readLong()
                val docAccessHash = r.readLong()
                val fileRef = r.readBytes()
                r.readInt() // date
                val mimeType = r.readString()
                val size = r.readLong()
                var strippedThumb: ByteArray? = null
                var preferredThumbType: String? = null
                if ((flags and (1 shl 0)) != 0) {
                    readVector(r) {
                        when (val pCid = r.readInt()) {
                            TlIds.PHOTO_STRIPPED_SIZE -> {
                                r.skipTlBytes() // type
                                strippedThumb = r.readBytes()
                            }
                            TlIds.PHOTO_SIZE -> {
                                val type = r.readString()
                                r.readInt() // w
                                r.readInt() // h
                                r.readInt() // size
                                if (preferredThumbType == null || type == "m" || type == "x") {
                                    preferredThumbType = type
                                }
                            }
                            TlIds.PHOTO_CACHED_SIZE -> {
                                val type = r.readString()
                                r.readInt() // w
                                r.readInt() // h
                                val cached = r.readBytes()
                                if (preferredThumbType == null) preferredThumbType = type
                                if (strippedThumb == null && cached.isNotEmpty()) {
                                    // Cached size is already raw JPEG
                                    strippedThumb = cached
                                }
                            }
                            else -> TlSkipTable.skipConstructor(pCid, r)
                        }
                    }
                }
                if ((flags and (1 shl 1)) != 0) TlSkipTable.skipVectorOfObjects(r) // video_thumbs
                val dcId = r.readInt()

                var fileName = ""
                var durationSec = 0.0
                var width = 0
                var height = 0
                var hasVideoAttr = false
                var isAnimatedOrSticker = false

                readVector(r) {
                    when (val aCid = r.readInt()) {
                        TlIds.DOC_ATTR_FILENAME -> fileName = r.readString()
                        TlIds.DOC_ATTR_VIDEO -> {
                            val vFlags = r.readInt()
                            hasVideoAttr = true
                            durationSec = r.readDouble()
                            width = r.readInt()
                            height = r.readInt()
                            if ((vFlags and (1 shl 2)) != 0) r.readInt() // preload_prefix_size
                            if ((vFlags and (1 shl 4)) != 0) r.readDouble() // video_start_ts
                            if ((vFlags and (1 shl 5)) != 0) r.skipTlBytes() // video_codec
                        }
                        TlIds.DOC_ATTR_ANIMATED, TlIds.DOC_ATTR_STICKER -> {
                            isAnimatedOrSticker = true
                            TlSkipTable.skipConstructor(aCid, r)
                        }
                        else -> TlSkipTable.skipConstructor(aCid, r)
                    }
                }

                if (isAnimatedOrSticker || size <= 0L) return null
                if (!TelegramVideoItem.isVideoDocument(mimeType, fileName, hasVideoAttr)) return null

                TelegramVideoItem(
                    chatKind = chat.kind,
                    chatId = chat.id,
                    chatAccessHash = chat.accessHash,
                    msgId = msgId,
                    docId = docId,
                    docAccessHash = docAccessHash,
                    fileReference = fileRef,
                    dcId = dcId,
                    size = size,
                    mimeType = mimeType.ifBlank { "video/mp4" },
                    fileName = fileName,
                    caption = caption,
                    durationSec = durationSec,
                    width = width,
                    height = height,
                    dateSec = dateSec,
                    strippedThumb = strippedThumb,
                    preferredThumbType = preferredThumbType,
                )
            }
            else -> {
                TlSkipTable.skipConstructor(cid, r)
                null
            }
        }
    }

    private inline fun readVector(r: TlReader, block: () -> Unit) {
        val vec = r.readInt()
        if (vec != TlIds.VECTOR) {
            throw IOException("Expected Vector (0x1cb5c415), got 0x${vec.toUInt().toString(16)}")
        }
        val count = r.readInt()
        repeat(count) { block() }
    }
}
