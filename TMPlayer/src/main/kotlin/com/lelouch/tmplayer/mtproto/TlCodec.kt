package com.lelouch.tmplayer.mtproto

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Exact Layer 237 + MTProto 2.0 constructor IDs (verified directly against
 * Telegram Desktop's official mtproto.tl and api.tl).
 */
internal object TlIds {
    // Core primitives / containers
    const val VECTOR: Int = 0x1cb5c415
    const val BOOL_FALSE: Int = 0xbc799737.toInt()
    const val BOOL_TRUE: Int = 0x997275b5.toInt()
    const val GZIP_PACKED: Int = 0x3072cfa1
    const val MSG_CONTAINER: Int = 0x73f1f8dc
    const val RPC_RESULT: Int = 0xf35c6d01.toInt()
    const val RPC_ERROR: Int = 0x2144ca19
    const val MSGS_ACK: Int = 0x62d6b459
    const val BAD_MSG_NOTIFICATION: Int = 0xa7eff811.toInt()
    const val BAD_SERVER_SALT: Int = 0xedab447b.toInt()
    const val NEW_SESSION_CREATED: Int = 0x9ec20908.toInt()
    const val PONG: Int = 0x347773c5
    const val PING: Int = 0x7abe77ec
    const val PING_DELAY_DISCONNECT: Int = 0xf3427b8c.toInt()
    const val FUTURE_SALTS: Int = 0xae500895.toInt()
    const val MSG_DETAILED_INFO: Int = 0x276d3ec6
    const val MSG_NEW_DETAILED_INFO: Int = 0x809db6df.toInt()

    // Handshake
    const val REQ_PQ_MULTI: Int = 0xbe7e8ef1.toInt()
    const val RES_PQ: Int = 0x05162463
    const val P_Q_INNER_DATA_DC: Int = 0xa9f55f95.toInt()
    const val REQ_DH_PARAMS: Int = 0xd712e4be.toInt()
    const val SERVER_DH_PARAMS_OK: Int = 0xd0e8075c.toInt()
    const val SERVER_DH_PARAMS_FAIL: Int = 0x79cb045d
    const val SERVER_DH_INNER_DATA: Int = 0xb5890dba.toInt()
    const val CLIENT_DH_INNER_DATA: Int = 0x6643b654
    const val SET_CLIENT_DH_PARAMS: Int = 0xf5045f1f.toInt()
    const val DH_GEN_OK: Int = 0x3bcbf734
    const val DH_GEN_RETRY: Int = 0x46dc1fb9
    const val DH_GEN_FAIL: Int = 0xa69dae02.toInt()

    // Layer / init
    const val INVOKE_WITH_LAYER: Int = 0xda9b0d0d.toInt()
    const val INIT_CONNECTION: Int = 0xc1cd5ea9.toInt()
    const val HELP_GET_CONFIG: Int = 0xc4f9186b.toInt()
    const val CONFIG: Int = 0xcc1a241e.toInt()
    const val DC_OPTION: Int = 0x18b7a10d

    // Auth
    const val CODE_SETTINGS: Int = 0xad253d78.toInt()
    const val AUTH_SEND_CODE: Int = 0xa677244f.toInt()
    const val AUTH_SENT_CODE: Int = 0x5e002502
    const val AUTH_SENT_CODE_SUCCESS: Int = 0x2390fe44
    const val AUTH_SIGN_IN: Int = 0x8d52a951.toInt()
    const val AUTH_AUTHORIZATION: Int = 0x2ea2c0d4
    const val AUTH_AUTHORIZATION_SIGN_UP_REQUIRED: Int = 0x44747e9a
    const val AUTH_EXPORT_LOGIN_TOKEN: Int = 0xb7e085fe.toInt()
    const val AUTH_IMPORT_LOGIN_TOKEN: Int = 0x95ac5ce4.toInt()
    const val AUTH_LOGIN_TOKEN: Int = 0x629f1980
    const val AUTH_LOGIN_TOKEN_MIGRATE_TO: Int = 0x068e9916
    const val AUTH_LOGIN_TOKEN_SUCCESS: Int = 0x390d5c5e
    const val AUTH_CHECK_PASSWORD: Int = 0xd18b4d16.toInt()
    const val AUTH_LOG_OUT: Int = 0x3e72ba19
    const val AUTH_LOGGED_OUT: Int = 0xc3a2835f.toInt()
    const val AUTH_EXPORT_AUTHORIZATION: Int = 0xe5bfffcd.toInt()
    const val AUTH_EXPORTED_AUTHORIZATION: Int = 0xb434e2b8.toInt()
    const val AUTH_IMPORT_AUTHORIZATION: Int = 0xa57a7dad.toInt()
    const val ACCOUNT_GET_PASSWORD: Int = 0x548a30f5
    const val ACCOUNT_PASSWORD: Int = 0x957b50fb.toInt()
    const val PASSWORD_KDF_ALGO_SRP: Int = 0x3a912d4a
    const val INPUT_CHECK_PASSWORD_SRP: Int = 0xd27ff082.toInt()

    // Users / Peers / Chats
    const val USERS_GET_USERS: Int = 0x0d91a548
    const val INPUT_USER_SELF: Int = 0xf7c1b13f.toInt()
    const val USER_EMPTY: Int = 0xd3bc4b7a.toInt()
    const val USER: Int = 0xb1b8cc83.toInt()

    const val PEER_USER: Int = 0x59511722
    const val PEER_CHAT: Int = 0x36c6019a
    const val PEER_CHANNEL: Int = 0xa2a5371e.toInt()

    const val INPUT_PEER_EMPTY: Int = 0x7f3b18ea
    const val INPUT_PEER_SELF: Int = 0x7da07ec9
    const val INPUT_PEER_CHAT: Int = 0x35a95cb9
    const val INPUT_PEER_USER: Int = 0xdde8a54c.toInt()
    const val INPUT_PEER_CHANNEL: Int = 0x27bcbbfc

    const val INPUT_CHANNEL: Int = 0xf35aec28.toInt()

    const val CHAT_EMPTY: Int = 0x29562865
    const val CHAT: Int = 0x41cbf256
    const val CHAT_FORBIDDEN: Int = 0x6592a1a7
    const val CHANNEL: Int = 0x7ad15240
    const val CHANNEL_FORBIDDEN: Int = 0x17d493d5

    // Dialogs & Messages
    const val DIALOG: Int = 0xfc89f7f3.toInt()
    const val DIALOG_FOLDER: Int = 0x71bd134c
    const val MESSAGES_GET_DIALOGS: Int = 0xa0f4cb4f.toInt()
    const val MESSAGES_DIALOGS: Int = 0x2dfdd993
    const val MESSAGES_DIALOGS_SLICE: Int = 0xd1747044.toInt()
    const val MESSAGES_DIALOGS_NOT_MODIFIED: Int = 0xf0e3e596.toInt()

    const val MESSAGES_SEARCH: Int = 0x29ee847a
    const val MESSAGES_GET_HISTORY: Int = 0x4423e6c5
    const val MESSAGES_GET_MESSAGES: Int = 0x63c66506
    const val CHANNELS_GET_MESSAGES: Int = 0xad8c9a23.toInt()
    const val INPUT_MESSAGE_ID: Int = 0xa676a322.toInt()

    const val MESSAGES_MESSAGES: Int = 0x1d73e7ea
    const val MESSAGES_MESSAGES_SLICE: Int = 0x5f206716
    const val MESSAGES_CHANNEL_MESSAGES: Int = 0xc776ba4e.toInt()
    const val MESSAGES_NOT_MODIFIED: Int = 0x74535f21

    const val FILTER_EMPTY: Int = 0x57e2f66c
    const val FILTER_VIDEO: Int = 0x9fc00e65.toInt()
    const val FILTER_DOCUMENT: Int = 0x9eddf188.toInt()

    const val MESSAGE_EMPTY: Int = 0x90a6ca84.toInt()
    const val MESSAGE: Int = 0x7600b9d3
    const val MESSAGE_SERVICE: Int = 0x7a800e0a

    const val MESSAGE_MEDIA_EMPTY: Int = 0x3ded6320
    const val MESSAGE_MEDIA_DOCUMENT: Int = 0x52d8ccd9
    const val MESSAGE_MEDIA_PHOTO: Int = 0xe216eb63.toInt()

    const val DOCUMENT_EMPTY: Int = 0x36f8c871
    const val DOCUMENT: Int = 0x8fd4c4d8.toInt()

    const val DOC_ATTR_IMAGE_SIZE: Int = 0x6c37c15c
    const val DOC_ATTR_ANIMATED: Int = 0x11b58939
    const val DOC_ATTR_STICKER: Int = 0x6319d612
    const val DOC_ATTR_VIDEO: Int = 0x43c57c48
    const val DOC_ATTR_AUDIO: Int = 0x9852f9c6.toInt()
    const val DOC_ATTR_FILENAME: Int = 0x15590068
    const val DOC_ATTR_HAS_STICKERS: Int = 0x9801d2f7.toInt()
    const val DOC_ATTR_CUSTOM_EMOJI: Int = 0xfd149899.toInt()

    const val PHOTO_SIZE_EMPTY: Int = 0x0e17e23c
    const val PHOTO_SIZE: Int = 0x75c78e60
    const val PHOTO_CACHED_SIZE: Int = 0x021e1ad6
    const val PHOTO_STRIPPED_SIZE: Int = 0xe0b0bc2e.toInt()
    const val PHOTO_SIZE_PROGRESSIVE: Int = 0xfa3efb95.toInt()
    const val PHOTO_PATH_SIZE: Int = 0xd8214d41.toInt()

    // Files / Streaming
    const val INPUT_DOCUMENT_FILE_LOCATION: Int = 0xbad07584.toInt()
    const val UPLOAD_GET_FILE: Int = 0xbe5335be.toInt()
    const val UPLOAD_FILE: Int = 0x096a18d5
    const val UPLOAD_FILE_CDN_REDIRECT: Int = 0xf18cda44.toInt()
    const val UPLOAD_GET_CDN_FILE: Int = 0x395f69da
    const val UPLOAD_CDN_FILE: Int = 0xa99fca4f.toInt()
}

internal class TlWriter(initialCapacity: Int = 256) {
    private val out = ByteArrayOutputStream(initialCapacity)

    fun writeInt(v: Int): TlWriter {
        out.write(v and 0xff)
        out.write((v ushr 8) and 0xff)
        out.write((v ushr 16) and 0xff)
        out.write((v ushr 24) and 0xff)
        return this
    }

    fun writeLong(v: Long): TlWriter {
        writeInt((v and 0xffffffffL).toInt())
        writeInt(((v ushr 32) and 0xffffffffL).toInt())
        return this
    }

    fun writeDouble(v: Double): TlWriter = writeLong(java.lang.Double.doubleToRawLongBits(v))

    fun writeRaw(bytes: ByteArray): TlWriter {
        out.write(bytes)
        return this
    }

    fun writeRaw(bytes: ByteArray, offset: Int, length: Int): TlWriter {
        out.write(bytes, offset, length)
        return this
    }

    fun writeBool(v: Boolean): TlWriter = writeInt(if (v) TlIds.BOOL_TRUE else TlIds.BOOL_FALSE)

    fun writeBytes(bytes: ByteArray): TlWriter {
        val len = bytes.size
        val headerSize: Int
        if (len < 254) {
            out.write(len)
            headerSize = 1
        } else {
            out.write(254)
            out.write(len and 0xff)
            out.write((len ushr 8) and 0xff)
            out.write((len ushr 16) and 0xff)
            headerSize = 4
        }
        out.write(bytes)
        val rem = (headerSize + len) and 3
        if (rem != 0) {
            repeat(4 - rem) { out.write(0) }
        }
        return this
    }

    fun writeString(s: String): TlWriter = writeBytes(s.toByteArray(Charsets.UTF_8))

    fun toByteArray(): ByteArray = out.toByteArray()
}

internal class TlReader(private val data: ByteArray, startOffset: Int = 0, private val endOffset: Int = data.size) {
    var position: Int = startOffset
        private set

    val remaining: Int get() = endOffset - position

    fun readInt(): Int {
        requireAvailable(4)
        val v = (data[position].toInt() and 0xff) or
            ((data[position + 1].toInt() and 0xff) shl 8) or
            ((data[position + 2].toInt() and 0xff) shl 16) or
            ((data[position + 3].toInt() and 0xff) shl 24)
        position += 4
        return v
    }

    fun peekInt(): Int {
        requireAvailable(4)
        return (data[position].toInt() and 0xff) or
            ((data[position + 1].toInt() and 0xff) shl 8) or
            ((data[position + 2].toInt() and 0xff) shl 16) or
            ((data[position + 3].toInt() and 0xff) shl 24)
    }

    fun readLong(): Long {
        val lo = readInt().toLong() and 0xffffffffL
        val hi = readInt().toLong() and 0xffffffffL
        return lo or (hi shl 32)
    }

    fun readDouble(): Double = java.lang.Double.longBitsToDouble(readLong())

    fun readBool(): Boolean = when (val id = readInt()) {
        TlIds.BOOL_TRUE -> true
        TlIds.BOOL_FALSE -> false
        else -> throw IllegalStateException("Expected Bool, got 0x${id.toUInt().toString(16)}")
    }

    fun readRaw(count: Int): ByteArray {
        requireAvailable(count)
        val out = data.copyOfRange(position, position + count)
        position += count
        return out
    }

    fun skip(count: Int) {
        requireAvailable(count)
        position += count
    }

    fun readBytes(): ByteArray {
        requireAvailable(1)
        val first = data[position++].toInt() and 0xff
        val len: Int
        val headerSize: Int
        if (first < 254) {
            len = first
            headerSize = 1
        } else {
            requireAvailable(3)
            len = (data[position].toInt() and 0xff) or
                ((data[position + 1].toInt() and 0xff) shl 8) or
                ((data[position + 2].toInt() and 0xff) shl 16)
            position += 3
            headerSize = 4
        }
        requireAvailable(len)
        val out = data.copyOfRange(position, position + len)
        position += len
        val rem = (headerSize + len) and 3
        if (rem != 0) {
            val pad = 4 - rem
            requireAvailable(pad)
            position += pad
        }
        return out
    }

    fun skipTlBytes() {
        requireAvailable(1)
        val first = data[position++].toInt() and 0xff
        val len: Int
        val headerSize: Int
        if (first < 254) {
            len = first
            headerSize = 1
        } else {
            requireAvailable(3)
            len = (data[position].toInt() and 0xff) or
                ((data[position + 1].toInt() and 0xff) shl 8) or
                ((data[position + 2].toInt() and 0xff) shl 16)
            position += 3
            headerSize = 4
        }
        val rem = (headerSize + len) and 3
        val pad = if (rem != 0) 4 - rem else 0
        skip(len + pad)
    }

    fun readString(): String = String(readBytes(), Charsets.UTF_8)

    fun readBytesRemaining(): ByteArray = readRaw(remaining)

    private fun requireAvailable(n: Int) {
        if (n < 0 || position + n > endOffset) {
            throw IndexOutOfBoundsException("TL read underflow: need $n bytes at $position/$endOffset")
        }
    }
}

internal fun ByteArray.readIntLE(offset: Int): Int =
    (this[offset].toInt() and 0xff) or
        ((this[offset + 1].toInt() and 0xff) shl 8) or
        ((this[offset + 2].toInt() and 0xff) shl 16) or
        ((this[offset + 3].toInt() and 0xff) shl 24)

internal fun ByteArray.readLongLE(offset: Int): Long {
    val lo = readIntLE(offset).toLong() and 0xffffffffL
    val hi = readIntLE(offset + 4).toLong() and 0xffffffffL
    return lo or (hi shl 32)
}

internal fun ByteArray.writeLongLE(offset: Int, v: Long) {
    ByteBuffer.wrap(this, offset, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(v)
}
