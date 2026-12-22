package com.lelouch.tmplayer

import com.lelouch.tmplayer.mtproto.MtCrypto
import com.lelouch.tmplayer.mtproto.PeerKind
import com.lelouch.tmplayer.mtproto.TelegramChat
import com.lelouch.tmplayer.mtproto.TelegramVideoItem
import com.lelouch.tmplayer.mtproto.TlIds
import com.lelouch.tmplayer.mtproto.TlReader
import com.lelouch.tmplayer.mtproto.TlSkipTable
import com.lelouch.tmplayer.mtproto.TlWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TMPlayerUnitTest {

    @Test
    fun aesIgeRoundTrip() {
        val key = MtCrypto.randomBytes(32)
        val iv = MtCrypto.randomBytes(32)
        val plain = MtCrypto.randomBytes(16 * 7)
        val enc = MtCrypto.aesIgeEncrypt(key, iv, plain)
        assertFalse(plain.contentEquals(enc))
        val dec = MtCrypto.aesIgeDecrypt(key, iv, enc)
        assertArrayEquals(plain, dec)
    }

    @Test
    fun aesCtrOffsetRoundTrip() {
        val key = MtCrypto.randomBytes(32)
        val iv = MtCrypto.randomBytes(16)
        val plain = ByteArray(100) { (it * 7).toByte() }
        // Encrypt entire buffer from offset 0 (CTR is symmetric)
        val cipherAll = MtCrypto.aesCtrDecrypt(key, iv, 0L, plain)
        // Decrypt a slice starting at non-block-aligned offset 21
        val sliceDec = MtCrypto.aesCtrDecrypt(key, iv, 21L, cipherAll.copyOfRange(21, 77))
        assertArrayEquals(plain.copyOfRange(21, 77), sliceDec)
    }

    @Test
    fun productionRsaKeyAndRsaPad() {
        val keys = MtCrypto.PRODUCTION_RSA_KEYS
        assertEquals(1, keys.size)
        val k = keys.first()
        assertEquals(2048, k.modulus.bitLength())
        assertEquals(65537L, k.exponent.toLong())

        val inner = MtCrypto.randomBytes(96)
        val encrypted = MtCrypto.rsaPadEncrypt(inner, k)
        assertEquals(256, encrypted.size)
    }

    @Test
    fun factorizePqSemiprimes() {
        val primePairs = listOf(
            1_000_000_007L to 1_000_000_009L,
            1_000_000_033L to 2_147_483_647L,
            49_979_687L to 67_867_967L,
        )
        for ((pExpected, qExpected) in primePairs) {
            val pq = pExpected * qExpected
            val (p, q) = MtCrypto.factorizePq(pq)
            assertEquals(pExpected, p)
            assertEquals(qExpected, q)
            assertEquals(pq, p * q)
        }
    }

    @Test
    fun tlBytesPaddingAllEdgeLengths() {
        val lengths = listOf(0, 1, 2, 3, 4, 5, 252, 253, 254, 255, 256, 300, 1024)
        for (len in lengths) {
            val payload = ByteArray(len) { (it and 0xff).toByte() }
            val encoded = TlWriter().writeBytes(payload).writeInt(0x12345678).toByteArray()
            assertEquals(0, encoded.size % 4)
            val reader = TlReader(encoded)
            assertArrayEquals(payload, reader.readBytes())
            assertEquals(0x12345678, reader.readInt())
            assertEquals(0, reader.remaining)
        }
    }

    @Test
    fun tlSkipTableSkipsLayer237Constructors() {
        val bytes = TlWriter()
            .writeInt(TlIds.PEER_CHANNEL)
            .writeLong(9876543210L)
            .writeInt(TlIds.DOC_ATTR_VIDEO)
            .writeInt(1 shl 2) // flags: bit 2 = preload_prefix_size
            .writeDouble(3600.5)
            .writeInt(1920)
            .writeInt(1080)
            .writeInt(65536) // preload_prefix_size
            .writeInt(0x0badcafe) // sentinel
            .toByteArray()

        val reader = TlReader(bytes)
        TlSkipTable.skipObject(reader) // peerChannel
        TlSkipTable.skipObject(reader) // documentAttributeVideo
        assertEquals(0x0badcafe, reader.readInt())
        assertEquals(0, reader.remaining)
    }

    @Test
    fun base64AndStrippedThumb() {
        val raw = ByteArray(47) { (it * 13).toByte() }
        val std = MtCrypto.base64Encode(raw, urlSafeNoPad = false)
        assertArrayEquals(raw, MtCrypto.base64Decode(std))

        val url = MtCrypto.base64Encode(raw, urlSafeNoPad = true)
        assertFalse(url.contains('+'))
        assertFalse(url.contains('/'))
        assertFalse(url.contains('='))
        assertArrayEquals(raw, MtCrypto.base64Decode(url))

        val stripped = byteArrayOf(1, 32, 24, 0x11, 0x22, 0x33)
        val jpeg = MtCrypto.strippedThumbToJpeg(stripped)
        assertNotNull(jpeg)
        assertEquals(0xff.toByte(), jpeg!![0])
        assertEquals(0xd8.toByte(), jpeg[1])
        assertEquals(0xff.toByte(), jpeg[jpeg.size - 2])
        assertEquals(0xd9.toByte(), jpeg[jpeg.size - 1])
    }

    @Test
    fun httpRangeParsing() {
        val total = 10_000L
        assertEquals(ByteRange(0L, 511L), TelegramStreamInterceptor.parseHttpRange("bytes=0-511", total))
        assertEquals(ByteRange(500L, 9999L), TelegramStreamInterceptor.parseHttpRange("bytes=500-", total))
        assertEquals(ByteRange(9000L, 9999L), TelegramStreamInterceptor.parseHttpRange("bytes=-1000", total))
        assertEquals(ByteRange(0L, 9999L), TelegramStreamInterceptor.parseHttpRange("bytes=0-999999", total))
        assertNull(TelegramStreamInterceptor.parseHttpRange("bytes=10000-10005", total))
        assertNull(TelegramStreamInterceptor.parseHttpRange("bytes=500-400", total))
        assertNull(TelegramStreamInterceptor.parseHttpRange("items=0-10", total))
    }

    @Test
    fun chatSerializationAndVideoHelpers() {
        val chats = listOf(
            TelegramChat(PeerKind.SELF, 1L, 0L, "Saved Messages", null, "Saved"),
            TelegramChat(PeerKind.CHANNEL, 123456L, 789012345L, "4K Movies", "movies4k", "Channel"),
        )
        val json = TMPlayerPrefs.serializeChats(chats)
        val parsed = TMPlayerPrefs.deserializeChats(json)
        assertEquals(chats, parsed)

        assertTrue(TelegramVideoItem.isVideoDocument("application/octet-stream", "Dune.Part.Two.2024.2160p.mkv", false))
        assertFalse(TelegramVideoItem.isVideoDocument("application/pdf", "notes.pdf", false))
        assertEquals("Dune Part Two 2024 2160p", TelegramVideoItem.cleanFileName("Dune.Part.Two.2024.2160p.mkv"))
        assertEquals(2024, TMPlayerFormatting.extractYear("Dune Part Two 2024 2160p"))
        assertEquals("1.50 GB", TMPlayerFormatting.formatFileSize((1.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("2h 05m", TMPlayerFormatting.formatDuration(7500L))
    }

    @Test
    fun miniQrMatchesNayukiBitForBit() {
        val payloads = listOf(
            "hi", // v1
            "https://tmplayer.org", // v2
            "tg://login?token=AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA", // v4
            "tg://login?token=ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_", // v5
            "a".repeat(115), // v7 (version info bits)
            "b".repeat(160), // v9 (multi-group RS blocks + version info)
            "c".repeat(205), // v10 (16-bit byte count + multi-group RS)
        )
        for (text in payloads) {
            val actual = MiniQrCode.encodeText(text)
            val seg = io.nayuki.qrcodegen.QrSegment.makeBytes(text.toByteArray(Charsets.UTF_8))
            val expected = io.nayuki.qrcodegen.QrCode.encodeSegments(
                listOf(seg),
                io.nayuki.qrcodegen.QrCode.Ecc.MEDIUM,
                1,
                10,
                actual.mask,
                false,
            )
            assertEquals("QR size mismatch for len=${text.length}", expected.size, actual.size)
            for (y in 0 until expected.size) {
                for (x in 0 until expected.size) {
                    assertEquals(
                        "QR module mismatch at ($x,$y) for len=${text.length}",
                        expected.getModule(x, y),
                        actual.getModule(x, y),
                    )
                }
            }
        }
    }

    @Test
    fun mediaTitleParserHandlesMessyTelegramReleases() {
        val dune = MediaTitleParser.parse("Dune.Part.Two.2024.2160p.WEB-DL.DDP5.1.Atmos.H.265-FLUX.mkv", "")
        assertEquals("Dune Part Two", dune.cleanTitle)
        assertEquals(2024, dune.year)
        assertFalse(dune.isTv)

        val kalki = MediaTitleParser.parse("[TG @MoviesHub] Kalki 2898 AD (2024) 1080p Telugu HDRip ESub.mkv", "")
        assertEquals("Kalki 2898 AD", kalki.cleanTitle)
        assertEquals(2024, kalki.year)
        assertFalse(kalki.isTv)

        val bb = MediaTitleParser.parse("Breaking.Bad.S02E07.Negro.y.Azul.1080p.BluRay.x264.mkv", "")
        assertEquals("Breaking Bad", bb.cleanTitle)
        assertEquals(2, bb.season)
        assertEquals(7, bb.episode)
        assertTrue(bb.isTv)

        val st = MediaTitleParser.parse("Stranger Things Season 4 Episode 9 (2022) 4K HDR.mkv", "")
        assertEquals("Stranger Things", st.cleanTitle)
        assertEquals(2022, st.year)
        assertEquals(4, st.season)
        assertEquals(9, st.episode)
        assertTrue(st.isTv)

        val fallback = MediaTitleParser.parse("VID_20240501.mp4", "Oppenheimer (2023) 1080p Dual Audio\n@SomeChannel")
        assertEquals("Oppenheimer", fallback.cleanTitle)
        assertEquals(2023, fallback.year)
    }

    @Test
    fun liveTmdbSearchAndFullDetails() {
        val hex = BuildConfig.TMDB_API_KEY_OBF.trim()
        assertTrue("Expected baked TMDB key in BuildConfig", hex.length >= 32)
        val raw = ByteArray(hex.length / 2) { i ->
            (hex.substring(i * 2, i * 2 + 2).toInt(16) xor ((0x6D + i * 17) and 0xff)).toByte()
        }
        val key = String(raw, Charsets.UTF_8).trim()
        val tmdb = TmdbMetadataClient(apiKeyProvider = { key })

        val duneParsed = MediaTitleParser.parse("Dune.Part.Two.2024.2160p.WEB-DL.mkv", "")
        val duneCard = tmdb.searchCard(duneParsed)
        assertNotNull(duneCard)
        assertTrue(duneCard!!.title.contains("Dune", ignoreCase = true))
        assertEquals(2024, duneCard.year)
        assertTrue(duneCard.posterUrl!!.startsWith("https://wsrv.nl/?url=image.tmdb.org/t/p/w500/"))

        val duneFull = tmdb.fetchFullDetails(duneCard)
        assertNotNull(duneFull)
        assertNotNull(duneFull!!.backdropUrl)
        assertTrue(duneFull.genres.isNotEmpty())
        assertTrue(duneFull.cast.isNotEmpty())
        assertTrue((duneFull.voteAverage ?: 0.0) > 7.0)
        assertTrue(duneFull.imdbId?.startsWith("tt") == true)

        val bbParsed = MediaTitleParser.parse("Breaking.Bad.S01E01.1080p.mkv", "")
        val bbCard = tmdb.searchCard(bbParsed)
        assertNotNull(bbCard)
        assertTrue(bbCard!!.isTv)
        val bbFull = tmdb.fetchFullDetails(bbCard, bbParsed.season, bbParsed.episode)
        assertNotNull(bbFull)
        assertEquals("Pilot", bbFull!!.episodeName)

        // Verify Jio-proof Cinemeta fallback directly (with no TMDB key)
        val cinemetaOnly = TmdbMetadataClient(apiKeyProvider = { "" }, allowCinemetaFallback = true)
        val cmCard = cinemetaOnly.searchCard(duneParsed)
        assertNotNull(cmCard)
        assertTrue(cmCard!!.posterUrl!!.startsWith("https://images.metahub.space/"))
        val cmFull = cinemetaOnly.fetchFullDetails(cmCard)
        assertNotNull(cmFull)
        assertTrue(cmFull!!.genres.isNotEmpty())
    }

    @Test
    fun liveTelegramDc2HandshakeAndConfig() {
        // Verifies live MTProto 2.0 DH-2048 handshake (req_pq_multi -> RSA_PAD -> req_DH_params -> set_client_DH_params -> dh_gen_ok)
        // against Telegram's real production DC2 server without needing any user login.
        val session = com.lelouch.tmplayer.mtproto.MtSession(
            dcId = 2,
            apiIdProvider = { 4 },
        )
        try {
            val pingId = 0x1122334455667788L
            val pingQuery = TlWriter(16)
                .writeInt(TlIds.PING)
                .writeLong(pingId)
                .toByteArray()
            // Perform handshake + help.getConfig (note: ping returns pong directly, help.getConfig returns RPC result!)
            val cfgQuery = TlWriter(8).writeInt(TlIds.HELP_GET_CONFIG).toByteArray()
            val resp = session.invoke(cfgQuery)
            val reader = TlReader(resp)
            val cid = reader.readInt()
            assertEquals("Expected Telegram Config constructor", TlIds.CONFIG, cid)
            assertNotNull(session.authKey)
            assertEquals(256, session.authKey!!.size)
            assertTrue(pingQuery.isNotEmpty())
        } finally {
            session.close()
        }
    }
}
