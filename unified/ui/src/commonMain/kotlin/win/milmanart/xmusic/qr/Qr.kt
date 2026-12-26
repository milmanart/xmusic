package win.milmanart.xmusic.qr

import kotlin.math.abs

/**
 * Minimal ISO/IEC 18004 QR encoder (Byte mode, EC level M, versions 1..10): the desktop's `xmusic/qr.py` in Kotlin, so
 * the phone shows the same codes as the PC without a new dependency.
 */

private class VersionSpec(
    val ecPerBlock: Int,
    val group1Blocks: Int,
    val group1Data: Int,
    val group2Blocks: Int,
    val group2Data: Int,
    val alignments: IntArray,
) {
    val dataCodewords: Int get() = group1Blocks * group1Data + group2Blocks * group2Data
}

private val VERSIONS_M = listOf(
    VersionSpec(10, 1, 16, 0, 0, intArrayOf()),
    VersionSpec(16, 1, 28, 0, 0, intArrayOf(6, 18)),
    VersionSpec(26, 1, 44, 0, 0, intArrayOf(6, 22)),
    VersionSpec(18, 2, 32, 0, 0, intArrayOf(6, 26)),
    VersionSpec(24, 2, 43, 0, 0, intArrayOf(6, 30)),
    VersionSpec(16, 4, 27, 0, 0, intArrayOf(6, 34)),
    VersionSpec(18, 4, 31, 0, 0, intArrayOf(6, 22, 38)),
    VersionSpec(22, 2, 38, 2, 39, intArrayOf(6, 24, 42)),
    VersionSpec(22, 3, 36, 2, 37, intArrayOf(6, 26, 46)),
    VersionSpec(26, 4, 43, 1, 44, intArrayOf(6, 28, 50)),
)

private object Gf {
    val exp = IntArray(512)
    val log = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            exp[i] = x
            log[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) exp[i] = exp[i - 255]
    }
}

private fun gfMul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else Gf.exp[Gf.log[a] + Gf.log[b]]

private fun rsGenerator(degree: Int): IntArray {
    var poly = intArrayOf(1)
    for (i in 0 until degree) {
        val root = Gf.exp[i]
        val next = IntArray(poly.size + 1)
        for (j in poly.indices) {
            next[j] = next[j] xor poly[j]
            next[j + 1] = next[j + 1] xor gfMul(poly[j], root)
        }
        poly = next
    }
    return poly
}

private fun rsRemainder(data: IntArray, degree: Int): IntArray {
    val gen = rsGenerator(degree)
    var res = IntArray(degree)
    for (b in data) {
        val factor = b xor res[0]
        val shifted = IntArray(degree)
        for (i in 1 until degree) shifted[i - 1] = res[i]
        res = shifted
        if (factor != 0) {
            for (i in 0 until degree) res[i] = res[i] xor gfMul(gen[i + 1], factor)
        }
    }
    return res
}

private fun pickVersion(nbytes: Int): Int {
    for (ver in 1..VERSIONS_M.size) {
        val v = VERSIONS_M[ver - 1]
        val countBits = if (ver < 10) 8 else 16
        if (4 + countBits + nbytes * 8 <= v.dataCodewords * 8) return ver
    }
    throw IllegalArgumentException("QR payload too large ($nbytes bytes > v10-M capacity)")
}

private fun encodeCodewords(payload: ByteArray, ver: Int): IntArray {
    val v = VERSIONS_M[ver - 1]
    val bits = ArrayList<Int>(v.dataCodewords * 8)
    fun push(value: Int, width: Int) {
        for (shift in width - 1 downTo 0) bits.add((value shr shift) and 1)
    }
    push(0b0100, 4)  // Byte mode
    push(payload.size, if (ver < 10) 8 else 16)
    for (byte in payload) push(byte.toInt() and 0xFF, 8)
    val capBits = v.dataCodewords * 8
    repeat(minOf(4, capBits - bits.size)) { bits.add(0) }
    while (bits.size % 8 != 0) bits.add(0)
    val codewords = ArrayList<Int>(v.dataCodewords)
    var i = 0
    while (i < bits.size) {
        var value = 0
        for (k in 0 until 8) value = (value shl 1) or bits[i + k]
        codewords.add(value)
        i += 8
    }
    val pad = intArrayOf(0xEC, 0x11)
    var idx = 0
    while (codewords.size < v.dataCodewords) {
        codewords.add(pad[idx and 1])
        idx++
    }

    val blocksData = ArrayList<IntArray>()
    val blocksEc = ArrayList<IntArray>()
    var pos = 0
    for ((count, length) in listOf(v.group1Blocks to v.group1Data, v.group2Blocks to v.group2Data)) {
        repeat(count) {
            val block = codewords.subList(pos, pos + length).toIntArray()
            pos += length
            blocksData.add(block)
            blocksEc.add(rsRemainder(block, v.ecPerBlock))
        }
    }
    val out = ArrayList<Int>()
    val maxData = blocksData.maxOf { it.size }
    for (i in 0 until maxData) {
        for (block in blocksData) if (i < block.size) out.add(block[i])
    }
    for (i in 0 until v.ecPerBlock) {
        for (ec in blocksEc) out.add(ec[i])
    }
    return out.toIntArray()
}

private class Template(val grid: Array<BooleanArray>, val functional: Array<BooleanArray>)

private fun formatCoords1(n: Int): List<Pair<Int, Int>> = listOf(
    8 to 0, 8 to 1, 8 to 2, 8 to 3, 8 to 4, 8 to 5, 8 to 7, 8 to 8,
    7 to 8, 5 to 8, 4 to 8, 3 to 8, 2 to 8, 1 to 8, 0 to 8,
)

private fun formatCoords2(n: Int): List<Pair<Int, Int>> = buildList {
    for (r in n - 1 downTo n - 7) add(r to 8)
    for (c in n - 8..n - 1) add(8 to c)
}

private fun formatBits(mask: Int): Int {
    val data = (0b00 shl 3) or mask  // EC level M = 00
    var rem = data shl 10
    for (shift in 4 downTo 0) {
        if ((rem and (1 shl (shift + 10))) != 0) rem = rem xor (0x537 shl shift)
    }
    return ((data shl 10) or rem) xor 0x5412
}

private fun versionBits(ver: Int): Int {
    var rem = ver shl 12
    for (shift in 5 downTo 0) {
        if ((rem and (1 shl (shift + 12))) != 0) rem = rem xor (0x1F25 shl shift)
    }
    return (ver shl 12) or rem
}

private fun buildTemplate(ver: Int): Template {
    val n = 17 + 4 * ver
    val grid = Array(n) { BooleanArray(n) }
    val functional = Array(n) { BooleanArray(n) }
    fun put(r: Int, c: Int, dark: Boolean) {
        if (r in 0 until n && c in 0 until n) {
            grid[r][c] = dark
            functional[r][c] = true
        }
    }
    fun finder(r0: Int, c0: Int) {
        for (dr in -1..7) {
            for (dc in -1..7) {
                val r = r0 + dr
                val c = c0 + dc
                if (r !in 0 until n || c !in 0 until n) continue
                val dark = when {
                    dr == -1 || dr == 7 || dc == -1 || dc == 7 -> false
                    dr == 0 || dr == 6 || dc == 0 || dc == 6 -> true
                    dr in 2..4 && dc in 2..4 -> true
                    else -> false
                }
                put(r, c, dark)
            }
        }
    }
    finder(0, 0)
    finder(0, n - 7)
    finder(n - 7, 0)

    val centers = VERSIONS_M[ver - 1].alignments
    for (cr in centers) {
        for (cc in centers) {
            if (functional[cr][cc]) continue
            for (dr in -2..2) {
                for (dc in -2..2) put(cr + dr, cc + dc, maxOf(abs(dr), abs(dc)) != 1)
            }
        }
    }

    for (i in 8 until n - 8) {
        put(6, i, (i and 1) == 0)
        put(i, 6, (i and 1) == 0)
    }
    put(4 * ver + 9, 8, true)  // dark module

    // The format areas are reserved here and written by applyFormat.
    for ((r, c) in formatCoords1(n) + formatCoords2(n)) functional[r][c] = true

    if (ver >= 7) {
        val info = versionBits(ver)
        for (i in 0 until 18) {
            val bit = ((info shr i) and 1) == 1
            put(i / 3, n - 11 + (i % 3), bit)
            put(n - 11 + (i % 3), i / 3, bit)
        }
    }
    return Template(grid, functional)
}

private fun placeData(grid: Array<BooleanArray>, functional: Array<BooleanArray>, codewords: IntArray) {
    val n = grid.size
    var bitIdx = 0
    val totalBits = codewords.size * 8
    var up = true
    var col = n - 1
    while (col > 0) {
        if (col == 6) col -= 1
        val rows = if (up) (n - 1 downTo 0) else (0 until n)
        for (row in rows) {
            for (c in intArrayOf(col, col - 1)) {
                if (functional[row][c]) continue
                if (bitIdx < totalBits) {
                    grid[row][c] = ((codewords[bitIdx shr 3] shr (7 - (bitIdx and 7))) and 1) == 1
                }
                bitIdx++
            }
        }
        up = !up
        col -= 2
    }
}

private fun maskBit(mask: Int, r: Int, c: Int): Boolean = when (mask) {
    0 -> ((r + c) and 1) == 0
    1 -> (r and 1) == 0
    2 -> (c % 3) == 0
    3 -> ((r + c) % 3) == 0
    4 -> (((r / 2) + (c / 3)) and 1) == 0
    5 -> ((r * c) and 1) + ((r * c) % 3) == 0
    6 -> ((((r * c) and 1) + ((r * c) % 3)) and 1) == 0
    else -> ((((r + c) and 1) + ((r + c) % 3)) and 1) == 0
}

private fun applyFormat(grid: Array<BooleanArray>, mask: Int) {
    val n = grid.size
    val format = formatBits(mask)
    val first = formatCoords1(n)
    val second = formatCoords2(n)
    for (i in 0 until 15) {
        val dark = ((format shr (14 - i)) and 1) == 1
        grid[first[i].first][first[i].second] = dark
        grid[second[i].first][second[i].second] = dark
    }
}

private fun penalty(grid: Array<BooleanArray>): Int {
    val n = grid.size
    val pattern1 = booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false)
    val pattern2 = booleanArrayOf(false, false, false, false, true, false, true, true, true, false, true)

    fun lineScore(seq: BooleanArray): Int {
        var score = 0
        var run = 1
        for (i in 1 until n) {
            if (seq[i] == seq[i - 1]) {
                run++
                if (run == 5) score += 3 else if (run > 5) score += 1
            } else {
                run = 1
            }
        }
        for (i in 0..n - 11) {
            var first = true
            var second = true
            for (k in 0 until 11) {
                if (seq[i + k] != pattern1[k]) first = false
                if (seq[i + k] != pattern2[k]) second = false
            }
            if (first || second) score += 40
        }
        return score
    }

    var score = 0
    for (r in 0 until n) score += lineScore(grid[r])
    for (c in 0 until n) score += lineScore(BooleanArray(n) { r -> grid[r][c] })
    for (r in 0 until n - 1) {
        for (c in 0 until n - 1) {
            val v = grid[r][c]
            if (grid[r][c + 1] == v && grid[r + 1][c] == v && grid[r + 1][c + 1] == v) score += 3
        }
    }
    var dark = 0
    for (row in grid) for (v in row) if (v) dark++
    val total = n * n
    return score + (abs(dark * 20 - total * 10) / total) * 10
}

/** Encodes UTF-8 [text] into a module matrix (`true` = dark); throws when it does not fit a version 1..10 code. */
fun qrMatrix(text: String): Array<BooleanArray> {
    val payload = text.encodeToByteArray()
    val ver = pickVersion(payload.size)
    val codewords = encodeCodewords(payload, ver)
    val template = buildTemplate(ver)
    placeData(template.grid, template.functional, codewords)
    val n = template.grid.size

    var best: Array<BooleanArray>? = null
    var bestScore = Int.MAX_VALUE
    for (mask in 0 until 8) {
        val candidate = Array(n) { r ->
            BooleanArray(n) { c ->
                template.grid[r][c] xor (!template.functional[r][c] && maskBit(mask, r, c))
            }
        }
        applyFormat(candidate, mask)
        val score = penalty(candidate)
        if (score < bestScore) {
            bestScore = score
            best = candidate
        }
    }
    return best!!
}
