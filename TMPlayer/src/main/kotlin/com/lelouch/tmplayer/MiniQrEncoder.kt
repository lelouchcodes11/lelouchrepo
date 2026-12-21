package com.lelouch.tmplayer

/**
 * Self-contained pure-Kotlin ISO/IEC 18004 QR Code encoder (Byte mode, ECC Medium,
 * Versions 1..10 — handles up to 213 UTF-8 bytes, well above Telegram's ~60-byte
 * `tg://login?token=...` URLs). Compiled directly into `classes.dex` so `TMPlayer.cs3`
 * has zero external runtime library dependencies on Android or CloudStream Desktop.
 */
internal class MiniQrCode private constructor(
    val size: Int,
    val mask: Int,
    private val modules: BooleanArray,
) {
    fun getModule(x: Int, y: Int): Boolean = modules[y * size + x]

    companion object {
        // ECC Medium parameters for Versions 1..10:
        // (totalCodewords, ecCodewordsPerBlock, numBlocksGroup1, dataCodewordsGroup1, numBlocksGroup2, dataCodewordsGroup2)
        private val VERSION_M_PARAMS = arrayOf(
            intArrayOf(0, 0, 0, 0, 0, 0), // unused v0
            intArrayOf(26, 10, 1, 16, 0, 0),   // v1  (21x21) max 14 bytes
            intArrayOf(44, 16, 1, 28, 0, 0),   // v2  (25x25) max 26 bytes
            intArrayOf(70, 26, 1, 44, 0, 0),   // v3  (29x29) max 42 bytes
            intArrayOf(100, 18, 2, 32, 0, 0),  // v4  (33x33) max 62 bytes
            intArrayOf(134, 24, 2, 43, 0, 0),  // v5  (37x37) max 84 bytes
            intArrayOf(172, 16, 4, 27, 0, 0),  // v6  (41x41) max 106 bytes
            intArrayOf(196, 18, 4, 31, 0, 0),  // v7  (45x45) max 122 bytes
            intArrayOf(242, 22, 2, 38, 2, 39), // v8  (49x49) max 152 bytes
            intArrayOf(292, 22, 3, 36, 2, 37), // v9  (53x53) max 180 bytes
            intArrayOf(346, 26, 4, 43, 1, 44), // v10 (57x57) max 213 bytes
        )

        private val ALIGNMENT_CENTERS = arrayOf(
            intArrayOf(),
            intArrayOf(),
            intArrayOf(6, 18),
            intArrayOf(6, 22),
            intArrayOf(6, 26),
            intArrayOf(6, 30),
            intArrayOf(6, 34),
            intArrayOf(6, 22, 38),
            intArrayOf(6, 24, 42),
            intArrayOf(6, 26, 46),
            intArrayOf(6, 28, 50),
        )

        fun encodeText(text: String): MiniQrCode {
            val data = text.toByteArray(Charsets.UTF_8)
            var version = -1
            for (v in 1..10) {
                val p = VERSION_M_PARAMS[v]
                val totalDataBytes = p[2] * p[3] + p[4] * p[5]
                val countBits = if (v <= 9) 8 else 16
                val neededBits = 4 + countBits + data.size * 8
                if (neededBits <= totalDataBytes * 8) {
                    version = v
                    break
                }
            }
            require(version in 1..10) { "QR payload too long (${data.size} bytes)" }

            val p = VERSION_M_PARAMS[version]
            val ecLen = p[1]
            val g1Blocks = p[2]
            val g1Data = p[3]
            val g2Blocks = p[4]
            val g2Data = p[5]
            val totalDataBytes = g1Blocks * g1Data + g2Blocks * g2Data

            // 1. Build bit stream: Byte mode (0100) + char count + payload + terminator + pad bytes
            val bits = BitBuffer()
            bits.append(0b0100, 4)
            bits.append(data.size, if (version <= 9) 8 else 16)
            for (b in data) bits.append(b.toInt() and 0xff, 8)

            val dataCapBits = totalDataBytes * 8
            bits.append(0, minOf(4, dataCapBits - bits.length))
            val rem = bits.length and 7
            if (rem != 0) bits.append(0, 8 - rem)
            var padByte = 0xEC
            while (bits.length < dataCapBits) {
                bits.append(padByte, 8)
                padByte = if (padByte == 0xEC) 0x11 else 0xEC
            }
            val rawData = bits.toBytes()

            // 2. Split into blocks, compute Reed-Solomon ECC, and interleave
            val dataBlocks = ArrayList<ByteArray>(g1Blocks + g2Blocks)
            val ecBlocks = ArrayList<ByteArray>(g1Blocks + g2Blocks)
            val rsGen = rsGeneratorPoly(ecLen)
            var pos = 0
            repeat(g1Blocks) {
                val block = rawData.copyOfRange(pos, pos + g1Data)
                pos += g1Data
                dataBlocks.add(block)
                ecBlocks.add(rsComputeRemainder(block, rsGen))
            }
            repeat(g2Blocks) {
                val block = rawData.copyOfRange(pos, pos + g2Data)
                pos += g2Data
                dataBlocks.add(block)
                ecBlocks.add(rsComputeRemainder(block, rsGen))
            }

            val codewords = ByteArray(p[0])
            var cwIdx = 0
            val maxDataLen = maxOf(g1Data, g2Data)
            for (i in 0 until maxDataLen) {
                for (b in dataBlocks) {
                    if (i < b.size) codewords[cwIdx++] = b[i]
                }
            }
            for (i in 0 until ecLen) {
                for (ec in ecBlocks) {
                    codewords[cwIdx++] = ec[i]
                }
            }

            // 3. Draw function patterns & data into matrix
            val size = version * 4 + 17
            val baseModules = BooleanArray(size * size)
            val isFunction = BooleanArray(size * size)

            fun setFunc(x: Int, y: Int, dark: Boolean) {
                baseModules[y * size + x] = dark
                isFunction[y * size + x] = true
            }

            // Timing patterns
            for (i in 0 until size) {
                setFunc(6, i, (i and 1) == 0)
                setFunc(i, 6, (i and 1) == 0)
            }

            // Finder patterns + separators
            fun drawFinder(cx: Int, cy: Int) {
                for (dy in -4..4) {
                    for (dx in -4..4) {
                        val xx = cx + dx
                        val yy = cy + dy
                        if (xx in 0 until size && yy in 0 until size) {
                            val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                            setFunc(xx, yy, dist != 2 && dist != 4)
                        }
                    }
                }
            }
            drawFinder(3, 3)
            drawFinder(size - 4, 3)
            drawFinder(3, size - 4)

            // Alignment patterns
            val centers = ALIGNMENT_CENTERS[version]
            for (i in centers.indices) {
                for (j in centers.indices) {
                    if ((i == 0 && j == 0) || (i == 0 && j == centers.lastIndex) || (i == centers.lastIndex && j == 0)) {
                        continue
                    }
                    val cx = centers[i]
                    val cy = centers[j]
                    for (dy in -2..2) {
                        for (dx in -2..2) {
                            val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                            setFunc(cx + dx, cy + dy, dist != 1)
                        }
                    }
                }
            }

            // Reserve format info + dark module
            drawFormatBits(baseModules, isFunction, size, mask = 0)

            // Version info for versions >= 7
            if (version >= 7) {
                drawVersionBits(baseModules, isFunction, size, version)
            }

            // Place data bits in zigzag columns
            var bitIdx = 0
            val totalBits = codewords.size * 8
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                for (vert in 0 until size) {
                    for (j in 0 until 2) {
                        val x = right - j
                        val upward = ((right + 1) and 2) == 0
                        val y = if (upward) size - 1 - vert else vert
                        if (!isFunction[y * size + x] && bitIdx < totalBits) {
                            val dark = (((codewords[bitIdx ushr 3].toInt() and 0xff) ushr (7 - (bitIdx and 7))) and 1) != 0
                            baseModules[y * size + x] = dark
                            bitIdx++
                        }
                    }
                }
                right -= 2
            }

            // 4. Evaluate all 8 masks and pick the lowest penalty (ISO/IEC 18004)
            var bestMask = 0
            var bestPenalty = Int.MAX_VALUE
            var bestModules = baseModules
            for (mask in 0 until 8) {
                val cand = baseModules.copyOf()
                for (y in 0 until size) {
                    for (x in 0 until size) {
                        if (!isFunction[y * size + x] && maskMatches(mask, x, y)) {
                            cand[y * size + x] = !cand[y * size + x]
                        }
                    }
                }
                drawFormatBits(cand, isFunction, size, mask)
                val pen = penaltyScore(cand, size)
                if (pen < bestPenalty) {
                    bestPenalty = pen
                    bestMask = mask
                    bestModules = cand
                }
            }
            return MiniQrCode(size, bestMask, bestModules)
        }

        private fun maskMatches(mask: Int, x: Int, y: Int): Boolean = when (mask) {
            0 -> ((x + y) and 1) == 0
            1 -> (y and 1) == 0
            2 -> (x % 3) == 0
            3 -> ((x + y) % 3) == 0
            4 -> (((x / 3) + (y / 2)) and 1) == 0
            5 -> ((x * y) % 2 + (x * y) % 3) == 0
            6 -> ((((x * y) % 2) + ((x * y) % 3)) and 1) == 0
            7 -> ((((x + y) % 2) + ((x * y) % 3)) and 1) == 0
            else -> false
        }

        private fun drawFormatBits(modules: BooleanArray, isFunction: BooleanArray, size: Int, mask: Int) {
            // ECC Medium format bits = 00 (0), combined with 3-bit mask
            val data = (0b00 shl 3) or mask
            var rem = data
            repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
            val bits = ((data shl 10) or rem) xor 0x5412

            fun set(x: Int, y: Int, dark: Boolean) {
                modules[y * size + x] = dark
                isFunction[y * size + x] = true
            }

            for (i in 0..5) set(8, i, ((bits ushr i) and 1) != 0)
            set(8, 7, ((bits ushr 6) and 1) != 0)
            set(8, 8, ((bits ushr 7) and 1) != 0)
            set(7, 8, ((bits ushr 8) and 1) != 0)
            for (i in 9..14) set(14 - i, 8, ((bits ushr i) and 1) != 0)

            for (i in 0..7) set(size - 1 - i, 8, ((bits ushr i) and 1) != 0)
            for (i in 8..14) set(8, size - 15 + i, ((bits ushr i) and 1) != 0)
            set(8, size - 8, true) // fixed dark module
        }

        private fun drawVersionBits(modules: BooleanArray, isFunction: BooleanArray, size: Int, version: Int) {
            var rem = version
            repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
            val bits = (version shl 12) or rem
            for (i in 0 until 18) {
                val dark = ((bits ushr i) and 1) != 0
                val a = size - 11 + (i % 3)
                val b = i / 3
                modules[b * size + a] = dark
                isFunction[b * size + a] = true
                modules[a * size + b] = dark
                isFunction[a * size + b] = true
            }
        }

        private fun penaltyScore(m: BooleanArray, size: Int): Int {
            var result = 0
            // Rule 1: adjacent modules in row/col with same color
            for (y in 0 until size) {
                var runColor = m[y * size]
                var runLen = 1
                for (x in 1 until size) {
                    val c = m[y * size + x]
                    if (c == runColor) {
                        runLen++
                        if (runLen == 5) result += 3 else if (runLen > 5) result += 1
                    } else {
                        runColor = c
                        runLen = 1
                    }
                }
            }
            for (x in 0 until size) {
                var runColor = m[x]
                var runLen = 1
                for (y in 1 until size) {
                    val c = m[y * size + x]
                    if (c == runColor) {
                        runLen++
                        if (runLen == 5) result += 3 else if (runLen > 5) result += 1
                    } else {
                        runColor = c
                        runLen = 1
                    }
                }
            }
            // Rule 2: 2x2 blocks of same color
            for (y in 0 until size - 1) {
                for (x in 0 until size - 1) {
                    val c = m[y * size + x]
                    if (c == m[y * size + x + 1] && c == m[(y + 1) * size + x] && c == m[(y + 1) * size + x + 1]) {
                        result += 3
                    }
                }
            }
            // Rule 3: finder-like 1:1:3:1:1 patterns
            for (y in 0 until size) {
                for (x in 0..size - 11) {
                    if (matchesFinderPatternRow(m, size, x, y)) result += 40
                }
            }
            for (x in 0 until size) {
                for (y in 0..size - 11) {
                    if (matchesFinderPatternCol(m, size, x, y)) result += 40
                }
            }
            // Rule 4: dark/light balance
            var dark = 0
            for (v in m) if (v) dark++
            val total = size * size
            val k = (kotlin.math.abs(dark * 20 - total * 10) + total - 1) / total - 1
            if (k > 0) result += k * 10
            return result
        }

        private fun matchesFinderPatternRow(m: BooleanArray, s: Int, x: Int, y: Int): Boolean {
            val base = y * s + x
            val a = m[base] && !m[base + 1] && m[base + 2] && m[base + 3] && m[base + 4] && !m[base + 5] && m[base + 6] &&
                !m[base + 7] && !m[base + 8] && !m[base + 9] && !m[base + 10]
            val b = !m[base] && !m[base + 1] && !m[base + 2] && !m[base + 3] && m[base + 4] && !m[base + 5] &&
                m[base + 6] && m[base + 7] && m[base + 8] && !m[base + 9] && m[base + 10]
            return a || b
        }

        private fun matchesFinderPatternCol(m: BooleanArray, s: Int, x: Int, y: Int): Boolean {
            fun g(dy: Int) = m[(y + dy) * s + x]
            val a = g(0) && !g(1) && g(2) && g(3) && g(4) && !g(5) && g(6) && !g(7) && !g(8) && !g(9) && !g(10)
            val b = !g(0) && !g(1) && !g(2) && !g(3) && g(4) && !g(5) && g(6) && g(7) && g(8) && !g(9) && g(10)
            return a || b
        }

        // Reed-Solomon over GF(2^8) with primitive polynomial 0x11D
        private fun gfMul(x: Int, y: Int): Int {
            var z = 0
            for (i in 7 downTo 0) {
                z = (z shl 1) xor ((z ushr 7) * 0x11D)
                z = z xor (((y ushr i) and 1) * x)
            }
            return z
        }

        private fun rsGeneratorPoly(degree: Int): ByteArray {
            val res = ByteArray(degree)
            res[degree - 1] = 1
            var root = 1
            for (i in 0 until degree) {
                for (j in 0 until degree) {
                    res[j] = gfMul(res[j].toInt() and 0xff, root).toByte()
                    if (j + 1 < degree) {
                        res[j] = ((res[j].toInt() and 0xff) xor (res[j + 1].toInt() and 0xff)).toByte()
                    }
                }
                root = gfMul(root, 0x02)
            }
            return res
        }

        private fun rsComputeRemainder(data: ByteArray, gen: ByteArray): ByteArray {
            val rem = ByteArray(gen.size)
            for (b in data) {
                val factor = (b.toInt() and 0xff) xor (rem[0].toInt() and 0xff)
                System.arraycopy(rem, 1, rem, 0, rem.size - 1)
                rem[rem.size - 1] = 0
                for (i in gen.indices) {
                    rem[i] = ((rem[i].toInt() and 0xff) xor gfMul(gen[i].toInt() and 0xff, factor)).toByte()
                }
            }
            return rem
        }

        private class BitBuffer {
            private var buf = ByteArray(64)
            var length: Int = 0
                private set

            fun append(value: Int, numBits: Int) {
                for (i in numBits - 1 downTo 0) {
                    val byteIdx = length ushr 3
                    if (byteIdx >= buf.size) buf = buf.copyOf(buf.size * 2)
                    if (((value ushr i) and 1) != 0) {
                        buf[byteIdx] = (buf[byteIdx].toInt() or (1 shl (7 - (length and 7)))).toByte()
                    }
                    length++
                }
            }

            fun toBytes(): ByteArray = buf.copyOf((length + 7) / 8)
        }
    }
}
