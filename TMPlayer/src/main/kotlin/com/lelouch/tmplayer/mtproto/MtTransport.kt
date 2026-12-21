package com.lelouch.tmplayer.mtproto

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

internal data class DcEndpoint(val dcId: Int, val host: String, val port: Int = 443)

internal object TelegramDcs {
    val DEFAULT_DCS: Map<Int, List<DcEndpoint>> = mapOf(
        1 to listOf(DcEndpoint(1, "149.154.175.50", 443), DcEndpoint(1, "149.154.175.53", 443)),
        2 to listOf(DcEndpoint(2, "149.154.167.51", 443), DcEndpoint(2, "149.154.167.50", 443)),
        3 to listOf(DcEndpoint(3, "149.154.175.100", 443)),
        4 to listOf(DcEndpoint(4, "149.154.167.91", 443), DcEndpoint(4, "149.154.167.92", 443)),
        5 to listOf(DcEndpoint(5, "149.154.171.5", 443), DcEndpoint(5, "91.108.56.130", 443)),
    )

    private val dynamicEndpoints = java.util.concurrent.ConcurrentHashMap<Int, List<DcEndpoint>>()

    fun registerEndpoints(dcId: Int, endpoints: List<DcEndpoint>) {
        if (endpoints.isNotEmpty()) dynamicEndpoints[dcId] = endpoints
    }

    fun endpointsFor(dcId: Int): List<DcEndpoint> =
        dynamicEndpoints[dcId] ?: DEFAULT_DCS[dcId] ?: DEFAULT_DCS.getValue(2)
}

internal class TransportErrorException(val transportCode: Int) :
    IOException("MTProto transport error: $transportCode")

/**
 * MTProto Intermediate TCP transport (`0xeeeeeeee` header, 4-byte LE length prefix).
 * Uses plain outbound TCP:443 to Telegram DCs, which works on Android and inside
 * CloudStream Desktop's Windows AppContainer sandbox (`internetClient` capability).
 */
internal class MtIntermediateTransport(
    private val host: String,
    private val port: Int,
    private val connectTimeoutMs: Int = 12_000,
    private val readTimeoutMs: Int = 30_000,
) : Closeable {
    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: BufferedOutputStream? = null

    val isConnected: Boolean
        get() = socket?.let { it.isConnected && !it.isClosed } == true

    fun connect() {
        close()
        val s = Socket()
        s.tcpNoDelay = true
        s.soTimeout = readTimeoutMs
        s.connect(InetSocketAddress(host, port), connectTimeoutMs)
        val out = BufferedOutputStream(s.getOutputStream(), 65536)
        val inp = DataInputStream(BufferedInputStream(s.getInputStream(), 65536))
        // Intermediate transport init magic: 0xeeeeeeee
        out.write(byteArrayOf(0xee.toByte(), 0xee.toByte(), 0xee.toByte(), 0xee.toByte()))
        out.flush()
        socket = s
        input = inp
        output = out
    }

    fun sendPacket(payload: ByteArray) {
        val out = output ?: throw IOException("Transport not connected")
        val len = payload.size
        out.write(len and 0xff)
        out.write((len ushr 8) and 0xff)
        out.write((len ushr 16) and 0xff)
        out.write((len ushr 24) and 0xff)
        out.write(payload)
        out.flush()
    }

    fun readPacket(): ByteArray {
        val inp = input ?: throw IOException("Transport not connected")
        val lenBuf = ByteArray(4)
        inp.readFully(lenBuf)
        val len = lenBuf.readIntLE(0)
        if (len < 0) {
            throw TransportErrorException(len)
        }
        if (len == 4) {
            val errBuf = ByteArray(4)
            inp.readFully(errBuf)
            val code = errBuf.readIntLE(0)
            throw TransportErrorException(code)
        }
        if (len > 32 * 1024 * 1024) {
            throw IOException("MTProto packet too large: $len")
        }
        val payload = ByteArray(len)
        inp.readFully(payload)
        return payload
    }

    override fun close() {
        runCatching { output?.close() }
        runCatching { input?.close() }
        runCatching { socket?.close() }
        output = null
        input = null
        socket = null
    }
}
