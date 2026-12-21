package com.lelouch.tmplayer.mtproto

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM MTProto 2.0 cryptographic primitives:
 * SHA-1, SHA-256, AES-256-IGE, AES-256-CTR, MTProto 2.0 KDF, Handshake tmp KDF,
 * Pollard's Rho PQ factorization, TDLib-compatible RSA_PAD, and Telegram 2FA SRP.
 */
internal object MtCrypto {
    val secureRandom = SecureRandom()

    data class TelegramRsaKey(
        val modulus: BigInteger,
        val exponent: BigInteger,
        val fingerprint: Long,
    )

    // Official Telegram production RSA public key from tdesktop/mtproto_dc_options.cpp
    private const val PROD_RSA_PEM_BODY =
        "MIIBCgKCAQEA6LszBcC1LGzyr992NzE0ieY+BSaOW622Aa9Bd4ZHLl+TuFQ4lo4g" +
            "5nKaMBwK/BIb9xUfg0Q29/2mgIR6Zr9krM7HjuIcCzFvDtr+L0GQjae9H0pRB2OO" +
            "62cECs5HKhT5DZ98K33vmWiLowc621dQuwKWSQKjWf50XYFw42h21P2KXUGyp2y/" +
            "+aEyZ+uVgLLQbRA1dEjSDZ2iGRy12Mk5gpYc397aYp438fsJoHIgJ2lgMv5h7WY9" +
            "t6N/byY9Nw9p21Og3AoXSL2q/2IJ1WRUhebgAdGVMlV1fkuOQoEzR7EdpqtQD9Cs" +
            "5+bfo3Nhmcyvk5ftB0WkJ9z6bNZ7yxrP8wIDAQAB"

    val PRODUCTION_RSA_KEYS: List<TelegramRsaKey> by lazy {
        listOf(parsePkcs1RsaKey(PROD_RSA_PEM_BODY))
    }

    internal fun parsePkcs1RsaKey(base64Der: String): TelegramRsaKey {
        val der = base64Decode(base64Der)
        var pos = 0
        fun readDerLen(): Int {
            val b = der[pos++].toInt() and 0xff
            if (b < 0x80) return b
            val count = b and 0x7f
            var len = 0
            repeat(count) { len = (len shl 8) or (der[pos++].toInt() and 0xff) }
            return len
        }
        require(der[pos++].toInt() == 0x30) { "Expected ASN.1 SEQUENCE" }
        readDerLen()
        require(der[pos++].toInt() == 0x02) { "Expected ASN.1 INTEGER (modulus)" }
        val modLen = readDerLen()
        val modBytes = der.copyOfRange(pos, pos + modLen)
        pos += modLen
        require(der[pos++].toInt() == 0x02) { "Expected ASN.1 INTEGER (exponent)" }
        val expLen = readDerLen()
        val expBytes = der.copyOfRange(pos, pos + expLen)

        val n = BigInteger(1, modBytes)
        val e = BigInteger(1, expBytes)
        val nNoLead = bigIntToUnsignedBytes(n)
        val eNoLead = bigIntToUnsignedBytes(e)
        val serialized = TlWriter(300).writeBytes(nNoLead).writeBytes(eNoLead).toByteArray()
        val fpHash = sha1(serialized)
        val fp = fpHash.readLongLE(12)
        return TelegramRsaKey(n, e, fp)
    }

    fun sha1(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-1")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { secureRandom.nextBytes(it) }

    fun aesIgeEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        require(key.size == 32 && iv.size == 32 && data.size % 16 == 0) {
            "Invalid AES-IGE params: key=${key.size}, iv=${iv.size}, len=${data.size}"
        }
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        val out = ByteArray(data.size)
        val iv1 = iv.copyOfRange(0, 16)
        val iv2 = iv.copyOfRange(16, 32)
        val block = ByteArray(16)
        val plain = ByteArray(16)

        var off = 0
        while (off < data.size) {
            System.arraycopy(data, off, plain, 0, 16)
            for (i in 0 until 16) block[i] = (plain[i].toInt() xor iv1[i].toInt()).toByte()
            val enc = cipher.doFinal(block)
            for (i in 0 until 16) {
                val c = (enc[i].toInt() xor iv2[i].toInt()).toByte()
                out[off + i] = c
                iv1[i] = c
                iv2[i] = plain[i]
            }
            off += 16
        }
        return out
    }

    fun aesIgeDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        require(key.size == 32 && iv.size == 32 && data.size % 16 == 0) {
            "Invalid AES-IGE params: key=${key.size}, iv=${iv.size}, len=${data.size}"
        }
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        val out = ByteArray(data.size)
        val iv1 = iv.copyOfRange(0, 16)
        val iv2 = iv.copyOfRange(16, 32)
        val block = ByteArray(16)
        val enc = ByteArray(16)

        var off = 0
        while (off < data.size) {
            System.arraycopy(data, off, enc, 0, 16)
            for (i in 0 until 16) block[i] = (enc[i].toInt() xor iv2[i].toInt()).toByte()
            val dec = cipher.doFinal(block)
            for (i in 0 until 16) {
                val p = (dec[i].toInt() xor iv1[i].toInt()).toByte()
                out[off + i] = p
                iv1[i] = enc[i]
                iv2[i] = p
            }
            off += 16
        }
        return out
    }

    fun aesCtrDecrypt(key: ByteArray, iv: ByteArray, fileOffset: Long, data: ByteArray): ByteArray {
        val counterIv = iv.copyOf()
        val blockIndex = fileOffset / 16L
        var carry = blockIndex
        for (i in 15 downTo 0) {
            val sum = (counterIv[i].toInt() and 0xff) + (carry and 0xffL)
            counterIv[i] = (sum and 0xffL).toByte()
            carry = sum ushr 8
            if (carry == 0L) break
        }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(counterIv))
        val skip = (fileOffset % 16L).toInt()
        return if (skip == 0) {
            cipher.doFinal(data)
        } else {
            val padded = ByteArray(skip + data.size)
            System.arraycopy(data, 0, padded, skip, data.size)
            val dec = cipher.doFinal(padded)
            dec.copyOfRange(skip, dec.size)
        }
    }

    /** MTProto 2.0 KDF (isClient=true -> x=0, isClient=false -> x=8). */
    fun kdfV2(authKey: ByteArray, msgKey: ByteArray, isClient: Boolean): Pair<ByteArray, ByteArray> {
        val x = if (isClient) 0 else 8
        val sha256a = sha256(msgKey, authKey.copyOfRange(x, x + 36))
        val sha256b = sha256(authKey.copyOfRange(40 + x, 40 + x + 36), msgKey)
        val aesKey = ByteArray(32)
        System.arraycopy(sha256a, 0, aesKey, 0, 8)
        System.arraycopy(sha256b, 8, aesKey, 8, 16)
        System.arraycopy(sha256a, 24, aesKey, 24, 8)
        val aesIv = ByteArray(32)
        System.arraycopy(sha256b, 0, aesIv, 0, 8)
        System.arraycopy(sha256a, 8, aesIv, 8, 16)
        System.arraycopy(sha256b, 24, aesIv, 24, 8)
        return aesKey to aesIv
    }

    /** Temporary AES key & IV used during DH handshake (`server_DH_params_ok` & `client_DH_inner_data`). */
    fun tmpKdf(serverNonce: ByteArray, newNonce: ByteArray): Pair<ByteArray, ByteArray> {
        val h1 = sha1(newNonce, serverNonce)
        val h2 = sha1(serverNonce, newNonce)
        val h3 = sha1(newNonce, newNonce)
        val tmpKey = ByteArray(32)
        System.arraycopy(h1, 0, tmpKey, 0, 20)
        System.arraycopy(h2, 0, tmpKey, 20, 12)
        val tmpIv = ByteArray(32)
        System.arraycopy(h2, 12, tmpIv, 0, 8)
        System.arraycopy(h3, 0, tmpIv, 8, 20)
        System.arraycopy(newNonce, 0, tmpIv, 28, 4)
        return tmpKey to tmpIv
    }

    /**
     * TDLib-exact MTProto 2.0 `RSA_PAD` encryption (`Handshake.cpp` lines 131-153).
     * Guarantees `aesEncrypted < modulus` before raw RSA exponentiation.
     */
    fun rsaPadEncrypt(innerData: ByteArray, rsaKey: TelegramRsaKey): ByteArray {
        require(innerData.size <= 144) { "p_q_inner_data too large: ${innerData.size}" }
        val dataWithPadding = ByteArray(192)
        System.arraycopy(innerData, 0, dataWithPadding, 0, innerData.size)
        val pad = randomBytes(192 - innerData.size)
        System.arraycopy(pad, 0, dataWithPadding, innerData.size, pad.size)

        val zeroIv = ByteArray(32)
        while (true) {
            val tempKey = randomBytes(32)
            val hash = sha256(tempKey, dataWithPadding)
            val dataWithHash = ByteArray(224)
            // Reversed dataWithPadding (192 bytes) || sha256(tempKey || dataWithPadding) (32 bytes)
            for (i in 0 until 192) {
                dataWithHash[i] = dataWithPadding[191 - i]
            }
            System.arraycopy(hash, 0, dataWithHash, 192, 32)

            val aesEncrypted = aesIgeEncrypt(tempKey, zeroIv, dataWithHash)
            val encHash = sha256(aesEncrypted)
            val keyAesEncrypted = ByteArray(256)
            for (i in 0 until 32) {
                keyAesEncrypted[i] = (tempKey[i].toInt() xor encHash[i].toInt()).toByte()
            }
            System.arraycopy(aesEncrypted, 0, keyAesEncrypted, 32, 224)

            val x = BigInteger(1, keyAesEncrypted)
            if (x < rsaKey.modulus) {
                val enc = x.modPow(rsaKey.exponent, rsaKey.modulus)
                return bigIntToFixedBytes(enc, 256)
            }
        }
    }

    /** Brent's Pollard-rho factorization for 64-bit `pq = p * q`, returning `(p, q)` with `p <= q`. */
    fun factorizePq(pq: Long): Pair<Long, Long> {
        require(pq > 3L) { "Invalid pq=$pq" }
        if (pq % 2L == 0L) return 2L to (pq / 2L)
        val n = BigInteger.valueOf(pq)
        var cVal = 1L
        while (true) {
            var y = BigInteger.valueOf(2L)
            val c = BigInteger.valueOf(cVal)
            var r = 1L
            var q = BigInteger.ONE
            var g = BigInteger.ONE
            var x = y
            var ys = y
            val m = 128L

            while (g == BigInteger.ONE) {
                x = y
                for (i in 0 until r) y = y.multiply(y).add(c).mod(n)
                var k = 0L
                while (k < r && g == BigInteger.ONE) {
                    ys = y
                    val lim = minOf(m, r - k)
                    for (i in 0 until lim) {
                        y = y.multiply(y).add(c).mod(n)
                        q = q.multiply(x.subtract(y).abs()).mod(n)
                    }
                    g = q.gcd(n)
                    k += m
                }
                r *= 2L
            }

            if (g == n) {
                do {
                    ys = ys.multiply(ys).add(c).mod(n)
                    g = x.subtract(ys).abs().gcd(n)
                } while (g == BigInteger.ONE)
            }

            if (g != BigInteger.ONE && g != n) {
                val p1 = g.longValueExact()
                val p2 = pq / p1
                return if (p1 <= p2) p1 to p2 else p2 to p1
            }
            cVal++
        }
    }

    /** Telegram 2FA Cloud Password SRP calculation (`account.getPassword` -> `inputCheckPasswordSRP`). */
    data class SrpResult(val srpId: Long, val aBytes: ByteArray, val m1Bytes: ByteArray)

    fun computeSrpCheck(
        password: String,
        srpId: Long,
        srpBBytes: ByteArray,
        salt1: ByteArray,
        salt2: ByteArray,
        gInt: Int,
        pBytes: ByteArray,
    ): SrpResult {
        val p = BigInteger(1, pBytes)
        val g = BigInteger.valueOf(gInt.toLong())
        val gB = BigInteger(1, srpBBytes)
        require(gB > BigInteger.ZERO && gB < p) { "Invalid SRP g_b" }

        fun h(vararg parts: ByteArray) = sha256(*parts)
        fun sh(data: ByteArray, salt: ByteArray) = h(salt, data, salt)
        fun ph1(pw: ByteArray, s1: ByteArray, s2: ByteArray) = sh(sh(pw, s1), s2)
        fun pbkdf2(pwHash: ByteArray, salt: ByteArray): ByteArray {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
            // PBKDF2WithHmacSHA512 expects char[], use raw byte-to-char? NO — Telegram passes raw bytes to HMAC!
            // Implement RFC 2898 PBKDF2-HMAC-SHA512 directly on ByteArray so arbitrary bytes in ph1 work identically on Android & JVM!
            return pbkdf2HmacSha512(pwHash, salt, 100_000, 64)
        }

        val pwBytes = password.toByteArray(Charsets.UTF_8)
        val xBytes = sh(pbkdf2(ph1(pwBytes, salt1, salt2), salt1), salt2)
        val x = BigInteger(1, xBytes)

        val p256 = bigIntToFixedBytes(p, 256)
        val g256 = bigIntToFixedBytes(g, 256)
        val k = BigInteger(1, h(p256, g256))

        val a = BigInteger(1, randomBytes(256))
        val gA = g.modPow(a, p)
        val a256 = bigIntToFixedBytes(gA, 256)
        val b256 = bigIntToFixedBytes(gB, 256)

        val u = BigInteger(1, h(a256, b256))
        require(u != BigInteger.ZERO) { "Invalid SRP u=0" }

        val gX = g.modPow(x, p)
        val kGx = k.multiply(gX).mod(p)
        var t = gB.subtract(kGx).mod(p)
        if (t.signum() < 0) t = t.add(p)

        val sA = t.modPow(a.add(u.multiply(x)), p)
        val kA = h(bigIntToFixedBytes(sA, 256))

        val hp = h(p256)
        val hg = h(g256)
        val hpXorHg = ByteArray(32) { i -> (hp[i].toInt() xor hg[i].toInt()).toByte() }
        val m1 = h(hpXorHg, h(salt1), h(salt2), a256, b256, kA)
        return SrpResult(srpId, a256, m1)
    }

    internal fun pbkdf2HmacSha512(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(password, "HmacSHA512"))
        val hLen = 64
        val blocks = (dkLen + hLen - 1) / hLen
        val out = ByteArray(blocks * hLen)
        val saltBlock = ByteArray(salt.size + 4)
        System.arraycopy(salt, 0, saltBlock, 0, salt.size)

        for (b in 1..blocks) {
            saltBlock[salt.size] = ((b ushr 24) and 0xff).toByte()
            saltBlock[salt.size + 1] = ((b ushr 16) and 0xff).toByte()
            saltBlock[salt.size + 2] = ((b ushr 8) and 0xff).toByte()
            saltBlock[salt.size + 3] = (b and 0xff).toByte()

            var u = mac.doFinal(saltBlock)
            val t = u.copyOf()
            for (iter in 1 until iterations) {
                u = mac.doFinal(u)
                for (i in 0 until hLen) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
            }
            System.arraycopy(t, 0, out, (b - 1) * hLen, hLen)
        }
        return out.copyOf(dkLen)
    }

    fun bigIntToFixedBytes(v: BigInteger, size: Int): ByteArray {
        val raw = bigIntToUnsignedBytes(v)
        if (raw.size == size) return raw
        if (raw.size > size) return raw.copyOfRange(raw.size - size, raw.size)
        val out = ByteArray(size)
        System.arraycopy(raw, 0, out, size - raw.size, raw.size)
        return out
    }

    fun bigIntToUnsignedBytes(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return if (b.size > 1 && b[0] == 0.toByte()) b.copyOfRange(1, b.size) else b
    }

    // Pure-Kotlin Base64 helpers (safe on Android API 21+ and JVM without android.util.Base64/java.util.Base64 quirks)
    private const val B64_STD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val B64_URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun base64Encode(data: ByteArray, urlSafeNoPad: Boolean = false): String {
        val alphabet = if (urlSafeNoPad) B64_URL else B64_STD
        val sb = StringBuilder((data.size * 4 + 2) / 3)
        var i = 0
        while (i < data.size) {
            val b0 = data[i++].toInt() and 0xff
            val has1 = i < data.size
            val b1 = if (has1) data[i++].toInt() and 0xff else 0
            val has2 = i < data.size
            val b2 = if (has2) data[i++].toInt() and 0xff else 0

            sb.append(alphabet[b0 ushr 2])
            sb.append(alphabet[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (has1) sb.append(alphabet[((b1 and 0x0f) shl 2) or (b2 ushr 6)]) else if (!urlSafeNoPad) sb.append('=')
            if (has2) sb.append(alphabet[b2 and 0x3f]) else if (!urlSafeNoPad) sb.append('=')
        }
        return sb.toString()
    }

    fun base64Decode(s: String): ByteArray {
        val clean = s.filter { !it.isWhitespace() && it != '=' }
        val out = ByteArray((clean.length * 3) / 4)
        var outPos = 0
        var buf = 0
        var bits = 0
        for (ch in clean) {
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> throw IllegalArgumentException("Invalid Base64 char: $ch")
            }
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                if (outPos < out.size) out[outPos++] = ((buf ushr bits) and 0xff).toByte()
            }
        }
        return if (outPos == out.size) out else out.copyOf(outPos)
    }

    /**
     * Converts Telegram's `photoStrippedSize` payload into a standard viewable JPEG byte array.
     * Matches Telegram's official stripped-thumbnail JPEG reconstruction algorithm.
     */
    fun strippedThumbToJpeg(stripped: ByteArray): ByteArray? {
        if (stripped.size >= 2 &&
            stripped[0] == 0xff.toByte() &&
            stripped[1] == 0xd8.toByte()
        ) {
            return stripped
        }
        if (stripped.size < 3 || stripped[0].toInt() != 1) return null
        val header = STRIPPED_JPEG_HEADER.copyOf()
        header[164] = stripped[1]
        header[166] = stripped[2]
        val out = ByteArray(header.size + (stripped.size - 3) + 2)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(stripped, 3, out, header.size, stripped.size - 3)
        out[out.size - 2] = 0xff.toByte()
        out[out.size - 1] = 0xd9.toByte()
        return out
    }

    // Standard Telegram JPEG quantization + Huffman header for stripped thumbnails (624 bytes)
    private val STRIPPED_JPEG_HEADER: ByteArray = byteArrayOf(
        0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46, 0x00, 0x01,
        0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0xff.toByte(), 0xdb.toByte(), 0x00, 0x43, 0x00, 0x28, 0x1c,
        0x1e, 0x23, 0x1e, 0x19, 0x28, 0x23, 0x21, 0x23, 0x2d, 0x2b, 0x28, 0x30, 0x3c, 0x64, 0x41, 0x3c, 0x37, 0x37,
        0x3c, 0x7b, 0x58, 0x5d, 0x49, 0x64, 0x91.toByte(), 0x80.toByte(), 0x99.toByte(), 0x96.toByte(), 0x8f.toByte(),
        0x80.toByte(), 0x8c.toByte(), 0x8a.toByte(), 0xa0.toByte(), 0xb4.toByte(), 0xe6.toByte(), 0xc3.toByte(),
        0xa0.toByte(), 0xaa.toByte(), 0xda.toByte(), 0xad.toByte(), 0x8a.toByte(), 0x8c.toByte(), 0xc8.toByte(),
        0xff.toByte(), 0xcb.toByte(), 0xda.toByte(), 0xee.toByte(), 0xf5.toByte(), 0xff.toByte(), 0xff.toByte(),
        0xff.toByte(), 0x9b.toByte(), 0xc1.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xfa.toByte(),
        0xff.toByte(), 0xe6.toByte(), 0xfd.toByte(), 0xff.toByte(), 0xf8.toByte(), 0xff.toByte(), 0xdb.toByte(), 0x00,
        0x43, 0x01, 0x2b, 0x2d, 0x2d, 0x3c, 0x35, 0x3c, 0x76, 0x41, 0x41, 0x76, 0xf8.toByte(), 0xa5.toByte(),
        0x8c.toByte(), 0xa5.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(),
        0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(),
        0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(),
        0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(),
        0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(),
        0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(),
        0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(),
        0xf8.toByte(), 0xf8.toByte(), 0xf8.toByte(), 0xff.toByte(), 0xc0.toByte(), 0x00, 0x11, 0x08, 0x00, 0x00, 0x00,
        0x00, 0x03, 0x01, 0x22, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01, 0xff.toByte(), 0xc4.toByte(), 0x00, 0x1f,
        0x00, 0x00, 0x01, 0x05, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0xff.toByte(), 0xc4.toByte(), 0x00,
        0xb5.toByte(), 0x10, 0x00, 0x02, 0x01, 0x03, 0x03, 0x02, 0x04, 0x03, 0x05, 0x05, 0x04, 0x04, 0x00, 0x00, 0x01,
        0x7d, 0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07, 0x22,
        0x71, 0x14, 0x32, 0x81.toByte(), 0x91.toByte(), 0xa1.toByte(), 0x08, 0x23, 0x42, 0xb1.toByte(), 0xc1.toByte(),
        0x15, 0x52, 0xd1.toByte(), 0xf0.toByte(), 0x24, 0x33, 0x62, 0x72, 0x82.toByte(), 0x09, 0x0a, 0x16, 0x17, 0x18,
        0x19, 0x1a, 0x25, 0x26, 0x27, 0x28, 0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45,
        0x46, 0x47, 0x48, 0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67,
        0x68, 0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x83.toByte(), 0x84.toByte(), 0x85.toByte(),
        0x86.toByte(), 0x87.toByte(), 0x88.toByte(), 0x89.toByte(), 0x8a.toByte(), 0x92.toByte(), 0x93.toByte(),
        0x94.toByte(), 0x95.toByte(), 0x96.toByte(), 0x97.toByte(), 0x98.toByte(), 0x99.toByte(), 0x9a.toByte(),
        0xa2.toByte(), 0xa3.toByte(), 0xa4.toByte(), 0xa5.toByte(), 0xa6.toByte(), 0xa7.toByte(), 0xa8.toByte(),
        0xa9.toByte(), 0xaa.toByte(), 0xb2.toByte(), 0xb3.toByte(), 0xb4.toByte(), 0xb5.toByte(), 0xb6.toByte(),
        0xb7.toByte(), 0xb8.toByte(), 0xb9.toByte(), 0xba.toByte(), 0xc2.toByte(), 0xc3.toByte(), 0xc4.toByte(),
        0xc5.toByte(), 0xc6.toByte(), 0xc7.toByte(), 0xc8.toByte(), 0xc9.toByte(), 0xca.toByte(), 0xd2.toByte(),
        0xd3.toByte(), 0xd4.toByte(), 0xd5.toByte(), 0xd6.toByte(), 0xd7.toByte(), 0xd8.toByte(), 0xd9.toByte(),
        0xda.toByte(), 0xe1.toByte(), 0xe2.toByte(), 0xe3.toByte(), 0xe4.toByte(), 0xe5.toByte(), 0xe6.toByte(),
        0xe7.toByte(), 0xe8.toByte(), 0xe9.toByte(), 0xea.toByte(), 0xf1.toByte(), 0xf2.toByte(), 0xf3.toByte(),
        0xf4.toByte(), 0xf5.toByte(), 0xf6.toByte(), 0xf7.toByte(), 0xf8.toByte(), 0xf9.toByte(), 0xfa.toByte(),
        0xff.toByte(), 0xc4.toByte(), 0x00, 0x1f, 0x01, 0x00, 0x03, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01,
        0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b,
        0xff.toByte(), 0xc4.toByte(), 0x00, 0xb5.toByte(), 0x11, 0x00, 0x02, 0x01, 0x02, 0x04, 0x04, 0x03, 0x04, 0x07,
        0x05, 0x04, 0x04, 0x00, 0x01, 0x02, 0x77, 0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12,
        0x41, 0x51, 0x07, 0x61, 0x71, 0x13, 0x22, 0x32, 0x81.toByte(), 0x08, 0x14, 0x42, 0x91.toByte(), 0xa1.toByte(),
        0xb1.toByte(), 0xc1.toByte(), 0x09, 0x23, 0x33, 0x52, 0xf0.toByte(), 0x15, 0x62, 0x72, 0xd1.toByte(), 0x0a,
        0x16, 0x24, 0x34, 0xe1.toByte(), 0x25, 0xf1.toByte(), 0x17, 0x18, 0x19, 0x1a, 0x26, 0x27, 0x28, 0x29, 0x2a,
        0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49, 0x4a, 0x53, 0x54, 0x55, 0x56,
        0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78,
        0x79, 0x7a, 0x82.toByte(), 0x83.toByte(), 0x84.toByte(), 0x85.toByte(), 0x86.toByte(), 0x87.toByte(),
        0x88.toByte(), 0x89.toByte(), 0x8a.toByte(), 0x92.toByte(), 0x93.toByte(), 0x94.toByte(), 0x95.toByte(),
        0x96.toByte(), 0x97.toByte(), 0x98.toByte(), 0x99.toByte(), 0x9a.toByte(), 0xa2.toByte(), 0xa3.toByte(),
        0xa4.toByte(), 0xa5.toByte(), 0xa6.toByte(), 0xa7.toByte(), 0xa8.toByte(), 0xa9.toByte(), 0xaa.toByte(),
        0xb2.toByte(), 0xb3.toByte(), 0xb4.toByte(), 0xb5.toByte(), 0xb6.toByte(), 0xb7.toByte(), 0xb8.toByte(),
        0xb9.toByte(), 0xba.toByte(), 0xc2.toByte(), 0xc3.toByte(), 0xc4.toByte(), 0xc5.toByte(), 0xc6.toByte(),
        0xc7.toByte(), 0xc8.toByte(), 0xc9.toByte(), 0xca.toByte(), 0xd2.toByte(), 0xd3.toByte(), 0xd4.toByte(),
        0xd5.toByte(), 0xd6.toByte(), 0xd7.toByte(), 0xd8.toByte(), 0xd9.toByte(), 0xda.toByte(), 0xe2.toByte(),
        0xe3.toByte(), 0xe4.toByte(), 0xe5.toByte(), 0xe6.toByte(), 0xe7.toByte(), 0xe8.toByte(), 0xe9.toByte(),
        0xea.toByte(), 0xf2.toByte(), 0xf3.toByte(), 0xf4.toByte(), 0xf5.toByte(), 0xf6.toByte(), 0xf7.toByte(),
        0xf8.toByte(), 0xf9.toByte(), 0xfa.toByte(), 0xff.toByte(), 0xda.toByte(), 0x00, 0x0c, 0x03, 0x01, 0x00, 0x02,
        0x11, 0x03, 0x11, 0x00, 0x3f, 0x00,
    )
}
