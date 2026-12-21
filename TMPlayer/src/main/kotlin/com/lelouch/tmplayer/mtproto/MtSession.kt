package com.lelouch.tmplayer.mtproto

import java.io.ByteArrayInputStream
import java.io.IOException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

internal class TelegramRpcException(val code: Int, val errorMessage: String) :
    IOException("Telegram RPC $code: $errorMessage") {
    fun migrationDc(): Int? {
        val prefixes = listOf("PHONE_MIGRATE_", "USER_MIGRATE_", "FILE_MIGRATE_", "NETWORK_MIGRATE_")
        for (p in prefixes) {
            if (errorMessage.startsWith(p)) {
                return errorMessage.substring(p.length).toIntOrNull()
            }
        }
        return null
    }

    fun floodWaitSeconds(): Int? {
        val prefix = "FLOOD_WAIT_"
        return if (errorMessage.startsWith(prefix)) errorMessage.substring(prefix.length).toIntOrNull() else null
    }
}

internal data class DcAuthState(
    val dcId: Int,
    val authKey: ByteArray,
    val serverSalt: Long,
    val authorized: Boolean = false,
)

/**
 * Thread-safe, synchronous MTProto 2.0 session for a single Telegram DC.
 * Handles DH-2048 handshake (RSA_PAD), Layer 237 initConnection, AES-256-IGE framing,
 * bad_server_salt / clock-skew recovery, gzip unpacking, and clean reconnects.
 */
internal class MtSession(
    val dcId: Int,
    private val apiIdProvider: () -> Int,
    initialAuth: DcAuthState? = null,
    private val onAuthUpdated: (DcAuthState) -> Unit = {},
) {
    private val lock = Any()
    private var transport: MtIntermediateTransport? = null

    @Volatile
    var authKey: ByteArray? = initialAuth?.authKey?.copyOf()
        private set

    private var authKeyId: Long = initialAuth?.authKey?.let { computeKeyId(it) } ?: 0L
    private var serverSalt: Long = initialAuth?.serverSalt ?: 0L
    private var authorizedFlag: Boolean = initialAuth?.authorized ?: false

    private var sessionId: Long = randomNonZeroLong()
    private var seqNo: Int = 0
    private var lastMsgId: Long = 0L
    private var timeOffsetSec: Long = 0L
    private var initialized: Boolean = false
    private val pendingAcks = ArrayList<Long>()

    fun markAuthorized(authorized: Boolean) {
        synchronized(lock) {
            authorizedFlag = authorized
            val key = authKey ?: return
            onAuthUpdated(DcAuthState(dcId, key.copyOf(), serverSalt, authorizedFlag))
        }
    }

    fun isAuthorized(): Boolean = synchronized(lock) { authKey != null && authorizedFlag }

    fun resetAuth() {
        synchronized(lock) {
            closeLocked()
            authKey = null
            authKeyId = 0L
            serverSalt = 0L
            authorizedFlag = false
            resetSessionStateLocked()
        }
    }

    fun close() {
        synchronized(lock) { closeLocked() }
    }

    private fun closeLocked() {
        runCatching { transport?.close() }
        transport = null
        initialized = false
    }

    private fun resetSessionStateLocked() {
        sessionId = randomNonZeroLong()
        seqNo = 0
        lastMsgId = 0L
        initialized = false
        pendingAcks.clear()
    }

    /**
     * Executes a serialized TL RPC query and returns the raw TL response payload
     * (with gzip already unpacked and rpc_error thrown as [TelegramRpcException]).
     */
    fun invoke(queryBytes: ByteArray): ByteArray {
        synchronized(lock) {
            var lastError: Throwable? = null
            for (attempt in 0 until 5) {
                try {
                    ensureConnectedAndKeyedLocked()
                    return invokeOnceLocked(queryBytes)
                } catch (e: TelegramRpcException) {
                    throw e
                } catch (e: TransportErrorException) {
                    lastError = e
                    closeLocked()
                    if (e.transportCode == -404) {
                        // Server no longer knows this auth_key; re-handshake fresh
                        authKey = null
                        authKeyId = 0L
                        serverSalt = 0L
                        authorizedFlag = false
                        resetSessionStateLocked()
                    }
                } catch (e: RetryableMtprotoException) {
                    lastError = e
                    if (e.resetSession) {
                        closeLocked()
                        resetSessionStateLocked()
                    }
                } catch (e: IOException) {
                    lastError = e
                    closeLocked()
                    if (attempt >= 3) throw e
                }
            }
            throw (lastError ?: IOException("MTProto invoke failed on DC $dcId"))
        }
    }

    private class RetryableMtprotoException(val resetSession: Boolean, msg: String) : IOException(msg)

    private fun ensureConnectedAndKeyedLocked() {
        if (transport?.isConnected != true) {
            connectSocketLocked()
        }
        if (authKey == null) {
            performDhHandshakeLocked()
        }
    }

    private fun connectSocketLocked() {
        val endpoints = TelegramDcs.endpointsFor(dcId)
        var lastEx: Throwable? = null
        for (ep in endpoints) {
            val t = MtIntermediateTransport(ep.host, ep.port)
            try {
                t.connect()
                transport = t
                return
            } catch (e: Throwable) {
                lastEx = e
                runCatching { t.close() }
            }
        }
        throw IOException("Could not connect to Telegram DC $dcId", lastEx)
    }

    private fun invokeOnceLocked(rawQuery: ByteArray): ByteArray {
        flushAcksIfNeededLocked()

        val payload = if (!initialized) {
            wrapInitConnection(rawQuery)
        } else {
            rawQuery
        }

        val reqMsgId = nextMsgIdLocked()
        val reqSeqNo = nextContentSeqNoLocked()
        sendEncryptedLocked(reqMsgId, reqSeqNo, payload)

        val deadline = System.currentTimeMillis() + 35_000L
        while (System.currentTimeMillis() < deadline) {
            val packet = transport?.readPacket() ?: throw IOException("Transport closed")
            val (srvMsgId, srvSeqNo, body) = decryptServerPacketLocked(packet)
            syncTimeFromServerMsgIdLocked(srvMsgId)
            if ((srvSeqNo and 1) != 0) {
                pendingAcks.add(srvMsgId)
            }
            val result = processIncomingLocked(reqMsgId, body)
            if (result != null) {
                initialized = true
                return result
            }
        }
        throw IOException("Timed out waiting for MTProto RPC reply on DC $dcId")
    }

    private fun flushAcksIfNeededLocked() {
        if (pendingAcks.size < 8) return
        val w = TlWriter(16 + pendingAcks.size * 8)
            .writeInt(TlIds.MSGS_ACK)
            .writeInt(TlIds.VECTOR)
            .writeInt(pendingAcks.size)
        for (id in pendingAcks) w.writeLong(id)
        pendingAcks.clear()
        sendEncryptedLocked(nextMsgIdLocked(), nextNonContentSeqNoLocked(), w.toByteArray())
    }

    private fun processIncomingLocked(expectedReqId: Long, body: ByteArray): ByteArray? {
        val reader = TlReader(body)
        if (reader.remaining < 4) return null
        return when (val cid = reader.readInt()) {
            TlIds.GZIP_PACKED -> {
                val unpacked = gunzip(reader.readBytes())
                processIncomingLocked(expectedReqId, unpacked)
            }
            TlIds.MSG_CONTAINER -> {
                val count = reader.readInt()
                var matched: ByteArray? = null
                repeat(count) {
                    val innerMsgId = reader.readLong()
                    val innerSeqNo = reader.readInt()
                    val innerLen = reader.readInt()
                    val innerBody = reader.readRaw(innerLen)
                    if ((innerSeqNo and 1) != 0) pendingAcks.add(innerMsgId)
                    val res = processIncomingLocked(expectedReqId, innerBody)
                    if (res != null) matched = res
                }
                matched
            }
            TlIds.RPC_RESULT -> {
                val reqId = reader.readLong()
                var innerBytes = reader.readBytesRemaining()
                if (innerBytes.size >= 4 && innerBytes.readIntLE(0) == TlIds.GZIP_PACKED) {
                    val gr = TlReader(innerBytes, 4)
                    innerBytes = gunzip(gr.readBytes())
                }
                if (reqId != expectedReqId) {
                    return null
                }
                if (innerBytes.size >= 4 && innerBytes.readIntLE(0) == TlIds.RPC_ERROR) {
                    val er = TlReader(innerBytes, 4)
                    val code = er.readInt()
                    val msg = er.readString()
                    initialized = true
                    throw TelegramRpcException(code, msg)
                }
                innerBytes
            }
            TlIds.NEW_SESSION_CREATED -> {
                reader.readLong() // first_msg_id
                reader.readLong() // unique_id
                val newSalt = reader.readLong()
                serverSalt = newSalt
                authKey?.let { onAuthUpdated(DcAuthState(dcId, it.copyOf(), serverSalt, authorizedFlag)) }
                null
            }
            TlIds.BAD_SERVER_SALT -> {
                val badMsgId = reader.readLong()
                reader.readInt() // bad_msg_seqno
                reader.readInt() // error_code
                val newSalt = reader.readLong()
                serverSalt = newSalt
                authKey?.let { onAuthUpdated(DcAuthState(dcId, it.copyOf(), serverSalt, authorizedFlag)) }
                if (badMsgId == expectedReqId) {
                    throw RetryableMtprotoException(resetSession = false, "bad_server_salt")
                }
                null
            }
            TlIds.BAD_MSG_NOTIFICATION -> {
                val badMsgId = reader.readLong()
                reader.readInt() // bad_msg_seqno
                val errCode = reader.readInt()
                if (badMsgId == expectedReqId) {
                    val reset = errCode == 32 || errCode == 33 || errCode == 48
                    if (errCode == 16 || errCode == 17) {
                        lastMsgId = 0L
                    }
                    throw RetryableMtprotoException(resetSession = reset, "bad_msg_notification=$errCode")
                }
                null
            }
            TlIds.MSGS_ACK, TlIds.PONG, TlIds.FUTURE_SALTS, TlIds.MSG_DETAILED_INFO, TlIds.MSG_NEW_DETAILED_INFO -> null
            else -> {
                // Unsolicited Updates / Push notices — safe to ignore while waiting for our RPC reply
                null
            }
        }
    }

    private fun wrapInitConnection(queryBytes: ByteArray): ByteArray {
        val apiId = apiIdProvider()
        val w = TlWriter(queryBytes.size + 128)
            .writeInt(TlIds.INVOKE_WITH_LAYER)
            .writeInt(TlSkipTable.LAYER)
            .writeInt(TlIds.INIT_CONNECTION)
            .writeInt(0) // flags
            .writeInt(apiId)
            .writeString("CloudStream")
            .writeString("Android 13")
            .writeString("1.0.0")
            .writeString("en")
            .writeString("")
            .writeString("en")
            .writeRaw(queryBytes)
        return w.toByteArray()
    }

    private fun sendEncryptedLocked(msgId: Long, msgSeqNo: Int, body: ByteArray) {
        val key = authKey ?: throw IOException("No auth key")
        val baseLen = 8 + 8 + 8 + 4 + 4 + body.size
        val minPad = 12
        val rem = (baseLen + minPad) % 16
        val padLen = minPad + if (rem == 0) 0 else (16 - rem)
        val plain = ByteArray(baseLen + padLen)
        val bb = ByteBuffer.wrap(plain).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(serverSalt)
        bb.putLong(sessionId)
        bb.putLong(msgId)
        bb.putInt(msgSeqNo)
        bb.putInt(body.size)
        System.arraycopy(body, 0, plain, 32, body.size)
        val pad = MtCrypto.randomBytes(padLen)
        System.arraycopy(pad, 0, plain, baseLen, padLen)

        val msgKeyLarge = MtCrypto.sha256(key.copyOfRange(88, 120), plain)
        val msgKey = msgKeyLarge.copyOfRange(8, 24)
        val (aesKey, aesIv) = MtCrypto.kdfV2(key, msgKey, isClient = true)
        val encrypted = MtCrypto.aesIgeEncrypt(aesKey, aesIv, plain)

        val packet = ByteArray(8 + 16 + encrypted.size)
        packet.writeLongLE(0, authKeyId)
        System.arraycopy(msgKey, 0, packet, 8, 16)
        System.arraycopy(encrypted, 0, packet, 24, encrypted.size)
        transport?.sendPacket(packet) ?: throw IOException("Transport not connected")
    }

    private data class DecryptedEnvelope(val msgId: Long, val seqNo: Int, val body: ByteArray)

    private fun decryptServerPacketLocked(packet: ByteArray): DecryptedEnvelope {
        val key = authKey ?: throw IOException("No auth key")
        if (packet.size < 40 || (packet.size - 24) % 16 != 0) {
            throw IOException("Malformed encrypted MTProto packet (len=${packet.size})")
        }
        val packetKeyId = packet.readLongLE(0)
        if (packetKeyId != authKeyId) {
            throw IOException("Auth key ID mismatch")
        }
        val msgKey = packet.copyOfRange(8, 24)
        val encrypted = packet.copyOfRange(24, packet.size)
        val (aesKey, aesIv) = MtCrypto.kdfV2(key, msgKey, isClient = false)
        val plain = MtCrypto.aesIgeDecrypt(aesKey, aesIv, encrypted)

        val expectedLarge = MtCrypto.sha256(key.copyOfRange(96, 128), plain)
        val expectedMsgKey = expectedLarge.copyOfRange(8, 24)
        if (!expectedMsgKey.contentEquals(msgKey)) {
            throw IOException("Server msg_key verification failed")
        }
        val r = TlReader(plain)
        r.readLong() // salt
        val respSession = r.readLong()
        if (respSession != sessionId) {
            throw IOException("Session ID mismatch")
        }
        val msgId = r.readLong()
        val msgSeqNo = r.readInt()
        val msgLen = r.readInt()
        if (msgLen < 0 || msgLen > r.remaining) {
            throw IOException("Invalid inner message length $msgLen")
        }
        val body = r.readRaw(msgLen)
        return DecryptedEnvelope(msgId, msgSeqNo, body)
    }

    // ---- DH-2048 Auth Key Exchange ----

    private fun performDhHandshakeLocked() {
        val nonce = MtCrypto.randomBytes(16)

        // 1. req_pq_multi
        val reqPq = TlWriter(24).writeInt(TlIds.REQ_PQ_MULTI).writeRaw(nonce).toByteArray()
        val resPqBytes = sendUnencryptedLocked(reqPq)
        val r1 = TlReader(resPqBytes)
        val resPqId = r1.readInt()
        if (resPqId != TlIds.RES_PQ) {
            throw IOException("Expected resPQ, got 0x${resPqId.toUInt().toString(16)}")
        }
        val r1Nonce = r1.readRaw(16)
        if (!r1Nonce.contentEquals(nonce)) throw IOException("resPQ nonce mismatch")
        val serverNonce = r1.readRaw(16)
        val pqBytes = r1.readBytes()
        val vecId = r1.readInt()
        if (vecId != TlIds.VECTOR) throw IOException("Expected fingerprint vector")
        val fpCount = r1.readInt()
        val serverFps = LongArray(fpCount) { r1.readLong() }

        val rsaKey = MtCrypto.PRODUCTION_RSA_KEYS.firstOrNull { k -> serverFps.any { it == k.fingerprint } }
            ?: throw IOException("No matching Telegram RSA key fingerprint found")

        val pqVal = BigInteger(1, pqBytes).longValueExact()
        val (pVal, qVal) = MtCrypto.factorizePq(pqVal)
        val pBytes = MtCrypto.bigIntToUnsignedBytes(BigInteger.valueOf(pVal))
        val qBytes = MtCrypto.bigIntToUnsignedBytes(BigInteger.valueOf(qVal))
        val newNonce = MtCrypto.randomBytes(32)

        // 2. req_DH_params with RSA_PAD(p_q_inner_data_dc)
        val innerPq = TlWriter(144)
            .writeInt(TlIds.P_Q_INNER_DATA_DC)
            .writeBytes(pqBytes)
            .writeBytes(pBytes)
            .writeBytes(qBytes)
            .writeRaw(nonce)
            .writeRaw(serverNonce)
            .writeRaw(newNonce)
            .writeInt(dcId)
            .toByteArray()
        val encryptedPq = MtCrypto.rsaPadEncrypt(innerPq, rsaKey)

        val reqDh = TlWriter(340)
            .writeInt(TlIds.REQ_DH_PARAMS)
            .writeRaw(nonce)
            .writeRaw(serverNonce)
            .writeBytes(pBytes)
            .writeBytes(qBytes)
            .writeLong(rsaKey.fingerprint)
            .writeBytes(encryptedPq)
            .toByteArray()
        val serverDhBytes = sendUnencryptedLocked(reqDh)

        val r2 = TlReader(serverDhBytes)
        val dhParamsId = r2.readInt()
        if (dhParamsId != TlIds.SERVER_DH_PARAMS_OK) {
            throw IOException("server_DH_params failed: 0x${dhParamsId.toUInt().toString(16)}")
        }
        if (!r2.readRaw(16).contentEquals(nonce)) throw IOException("DH nonce mismatch")
        if (!r2.readRaw(16).contentEquals(serverNonce)) throw IOException("DH serverNonce mismatch")
        val encryptedAnswer = r2.readBytes()

        val (tmpAesKey, tmpAesIv) = MtCrypto.tmpKdf(serverNonce, newNonce)
        val answerWithHash = MtCrypto.aesIgeDecrypt(tmpAesKey, tmpAesIv, encryptedAnswer)
        val expectedSha1 = answerWithHash.copyOfRange(0, 20)
        val rInner = TlReader(answerWithHash, 20)
        val innerId = rInner.readInt()
        if (innerId != TlIds.SERVER_DH_INNER_DATA) {
            throw IOException("Expected server_DH_inner_data, got 0x${innerId.toUInt().toString(16)}")
        }
        if (!rInner.readRaw(16).contentEquals(nonce)) throw IOException("DH inner nonce mismatch")
        if (!rInner.readRaw(16).contentEquals(serverNonce)) throw IOException("DH inner serverNonce mismatch")
        val gInt = rInner.readInt()
        val dhPrimeBytes = rInner.readBytes()
        val gABytes = rInner.readBytes()
        val serverTime = rInner.readInt()
        val innerEnd = rInner.position
        val actualSha1 = MtCrypto.sha1(answerWithHash.copyOfRange(20, innerEnd))
        if (!actualSha1.contentEquals(expectedSha1)) {
            throw IOException("server_DH_inner_data SHA-1 mismatch")
        }

        timeOffsetSec = serverTime.toLong() - (System.currentTimeMillis() / 1000L)

        // 3. Compute g_b and shared auth_key
        val p = BigInteger(1, dhPrimeBytes)
        val g = BigInteger.valueOf(gInt.toLong())
        val gA = BigInteger(1, gABytes)
        val b = BigInteger(1, MtCrypto.randomBytes(256))
        val gB = g.modPow(b, p)
        val gBBytes = MtCrypto.bigIntToUnsignedBytes(gB)
        val sharedKey = MtCrypto.bigIntToFixedBytes(gA.modPow(b, p), 256)

        val clientInner = TlWriter(320)
            .writeInt(TlIds.CLIENT_DH_INNER_DATA)
            .writeRaw(nonce)
            .writeRaw(serverNonce)
            .writeLong(0L) // retry_id
            .writeBytes(gBBytes)
            .toByteArray()
        val clientSha1 = MtCrypto.sha1(clientInner)
        val unpaddedLen = 20 + clientInner.size
        val paddedLen = (unpaddedLen + 15) and -16
        val clientPlain = ByteArray(paddedLen)
        System.arraycopy(clientSha1, 0, clientPlain, 0, 20)
        System.arraycopy(clientInner, 0, clientPlain, 20, clientInner.size)
        if (paddedLen > unpaddedLen) {
            val pad = MtCrypto.randomBytes(paddedLen - unpaddedLen)
            System.arraycopy(pad, 0, clientPlain, unpaddedLen, pad.size)
        }
        val encryptedClient = MtCrypto.aesIgeEncrypt(tmpAesKey, tmpAesIv, clientPlain)

        val setClientDh = TlWriter(paddedLen + 64)
            .writeInt(TlIds.SET_CLIENT_DH_PARAMS)
            .writeRaw(nonce)
            .writeRaw(serverNonce)
            .writeBytes(encryptedClient)
            .toByteArray()
        val dhAnswer = sendUnencryptedLocked(setClientDh)

        val r3 = TlReader(dhAnswer)
        val ansId = r3.readInt()
        if (ansId != TlIds.DH_GEN_OK) {
            throw IOException("set_client_DH_params rejected: 0x${ansId.toUInt().toString(16)}")
        }
        if (!r3.readRaw(16).contentEquals(nonce)) throw IOException("dh_gen_ok nonce mismatch")
        if (!r3.readRaw(16).contentEquals(serverNonce)) throw IOException("dh_gen_ok serverNonce mismatch")
        val newNonceHash1 = r3.readRaw(16)

        val authKeyAuxHash = MtCrypto.sha1(sharedKey).copyOfRange(0, 8)
        val expectedHash1 = MtCrypto.sha1(newNonce, byteArrayOf(1), authKeyAuxHash).copyOfRange(4, 20)
        if (!expectedHash1.contentEquals(newNonceHash1)) {
            throw IOException("dh_gen_ok new_nonce_hash1 mismatch")
        }

        authKey = sharedKey
        authKeyId = computeKeyId(sharedKey)
        serverSalt = newNonce.readLongLE(0) xor serverNonce.readLongLE(0)
        authorizedFlag = false
        resetSessionStateLocked()
        onAuthUpdated(DcAuthState(dcId, sharedKey.copyOf(), serverSalt, false))
    }

    private fun sendUnencryptedLocked(body: ByteArray): ByteArray {
        val msgId = nextMsgIdLocked()
        val packet = ByteArray(8 + 8 + 4 + body.size)
        val bb = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        bb.putLong(0L) // auth_key_id = 0 for unencrypted
        bb.putLong(msgId)
        bb.putInt(body.size)
        System.arraycopy(body, 0, packet, 20, body.size)
        val t = transport ?: throw IOException("Transport not connected")
        t.sendPacket(packet)
        val resp = t.readPacket()
        if (resp.size < 20) throw IOException("Short unencrypted MTProto response: ${resp.size}")
        val respLen = resp.readIntLE(16)
        if (respLen < 0 || 20 + respLen > resp.size) throw IOException("Bad unencrypted length: $respLen")
        return resp.copyOfRange(20, 20 + respLen)
    }

    private fun nextMsgIdLocked(): Long {
        val nowMs = System.currentTimeMillis() + timeOffsetSec * 1000L
        val sec = nowMs / 1000L
        val sub = ((nowMs % 1000L) shl 32) / 1000L
        var id = (sec shl 32) or (sub and 0xfffffffcL)
        if (id <= lastMsgId) {
            id = lastMsgId + 4L
        }
        lastMsgId = id
        return id
    }

    private fun syncTimeFromServerMsgIdLocked(serverMsgId: Long) {
        val serverSec = serverMsgId ushr 32
        val localSec = System.currentTimeMillis() / 1000L
        val diff = serverSec - localSec
        if (kotlin.math.abs(diff - timeOffsetSec) > 30L) {
            timeOffsetSec = diff
        }
    }

    private fun nextContentSeqNoLocked(): Int {
        val s = seqNo * 2 + 1
        seqNo++
        return s
    }

    private fun nextNonContentSeqNoLocked(): Int = seqNo * 2

    private fun gunzip(compressed: ByteArray): ByteArray =
        GZIPInputStream(ByteArrayInputStream(compressed)).use { it.readBytes() }

    companion object {
        fun computeKeyId(authKey: ByteArray): Long = MtCrypto.sha1(authKey).readLongLE(12)

        private fun randomNonZeroLong(): Long {
            while (true) {
                val v = MtCrypto.randomBytes(8).readLongLE(0)
                if (v != 0L) return v
            }
        }
    }
}
