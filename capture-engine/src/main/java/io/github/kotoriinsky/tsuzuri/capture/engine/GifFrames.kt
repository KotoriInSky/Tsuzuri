package io.github.kotoriinsky.tsuzuri.capture.engine

/**
 * 逐帧解 GIF，每帧给出合成好的整幅画面。
 *
 * 只为在来源应用进程里认图用：不碰系统解码器，内存只有画布大小，认出来就能中途停下。
 * 文件残缺时给出已经解出的帧，不抛异常。
 */
object GifFrames {
    /** 画布上限，防止畸形文件头吃光来源应用的内存。 */
    private const val MAX_PIXELS = 4_000_000

    /** [onFrame] 收到的像素数组会被下一帧复用；返回 false 就停。返回值是解出的帧数。 */
    fun forEach(bytes: ByteArray, maxFrames: Int, onFrame: (pixels: IntArray, width: Int, height: Int) -> Boolean): Int = try {
        Reader(bytes).run(maxFrames, onFrame)
    } catch (_: IndexOutOfBoundsException) {
        0
    }

    /** 文件里所有调色板的颜色；只跳着读区块，不解画面。文件残缺时给出已读到的。 */
    fun colors(bytes: ByteArray): ColorSet = ColorSet().also {
        try { Reader(bytes).colors(it) } catch (_: IndexOutOfBoundsException) { }
    }

    private class Reader(private val b: ByteArray) {
        private var pos = 0
        private fun byte() = b[pos++].toInt() and 255
        private fun short() = byte() or (byte() shl 8)

        private fun palette(packed: Int): IntArray? {
            if (packed and 0x80 == 0) return null
            return IntArray(2 shl (packed and 7)) { (255 shl 24) or (byte() shl 16) or (byte() shl 8) or byte() }
        }

        private fun skipBlocks() {
            while (true) { val n = byte(); if (n == 0) return; pos += n }
        }

        fun colors(out: ColorSet) {
            pos = 10
            val packed = byte()
            pos += 2
            palette(packed)?.forEach(out::add)
            while (true) when (byte()) {
                0x21 -> { pos++; skipBlocks() }
                0x2C -> { pos += 8; palette(byte())?.forEach(out::add); pos++; skipBlocks() }
                0 -> Unit
                else -> return
            }
        }

        fun run(maxFrames: Int, onFrame: (IntArray, Int, Int) -> Boolean): Int {
            if (b.size < 13 || b[0].toInt() != 'G'.code || b[1].toInt() != 'I'.code || b[2].toInt() != 'F'.code) return 0
            pos = 6
            val width = short()
            val height = short()
            if (width == 0 || height == 0 || width.toLong() * height > MAX_PIXELS) return 0
            val packed = byte()
            pos += 2
            val global = palette(packed)
            val canvas = IntArray(width * height)
            var saved: IntArray? = null
            var frames = 0
            var transparent = -1
            var disposal = 0
            try {
                while (frames < maxFrames) {
                    when (byte()) {
                        0x21 -> if (byte() == 0xF9) {
                            val size = byte()
                            val next = pos + size
                            val flags = byte()
                            pos += 2
                            val index = byte()
                            disposal = flags shr 2 and 7
                            transparent = if (flags and 1 != 0) index else -1
                            pos = next
                            skipBlocks()
                        } else skipBlocks()
                        0x2C -> {
                            val x = short(); val y = short(); val w = short(); val h = short()
                            val flags = byte()
                            val colors = palette(flags) ?: global ?: return frames
                            if (disposal == 3) saved = canvas.copyOf()
                            draw(canvas, width, height, x, y, w, h, flags and 0x40 != 0, colors, transparent)
                            frames++
                            if (!onFrame(canvas, width, height)) return frames
                            when (disposal) {
                                2 -> for (row in y until minOf(y + h, height)) {
                                    if (x < width) canvas.fill(0, row * width + x, row * width + minOf(x + w, width))
                                }
                                3 -> saved?.copyInto(canvas)
                            }
                            transparent = -1
                            disposal = 0
                        }
                        0x3B -> return frames
                        0 -> Unit
                        else -> return frames
                    }
                }
            } catch (_: IndexOutOfBoundsException) {
                return frames
            }
            return frames
        }

        private val prefix = IntArray(4096)
        private val suffix = ByteArray(4096)
        private val stack = ByteArray(4097)

        private fun draw(
            canvas: IntArray, cw: Int, ch: Int, x: Int, y: Int, w: Int, h: Int,
            interlaced: Boolean, colors: IntArray, transparent: Int,
        ) {
            val min = byte()
            if (min !in 1..11) { skipBlocks(); return }
            val clear = 1 shl min
            for (i in 0 until clear) suffix[i] = i.toByte()
            var size = min + 1
            var next = clear + 2
            var old = -1
            var first = 0
            var datum = 0
            var bits = 0
            var block = 0
            var column = 0
            var row = 0
            var pass = 0
            var step = if (interlaced) 8 else 1
            fun put(index: Int) {
                if (row < h) {
                    val px = x + column
                    val py = y + row
                    if (index != transparent && index < colors.size && px < cw && py < ch) canvas[py * cw + px] = colors[index]
                }
                if (++column == w) {
                    column = 0
                    row += step
                    while (interlaced && row >= h && pass < 3) {
                        pass++
                        row = 4 shr (pass - 1)
                        step = 8 shr (pass - 1)
                    }
                }
            }
            while (true) {
                while (bits < size) {
                    if (block == 0) {
                        block = byte()
                        if (block == 0) return
                    }
                    datum = datum or (byte() shl bits)
                    bits += 8
                    block--
                }
                var code = datum and ((1 shl size) - 1)
                datum = datum ushr size
                bits -= size
                if (code == clear) {
                    size = min + 1
                    next = clear + 2
                    old = -1
                    continue
                }
                if (code == clear + 1 || code > next || (code == next && old < 0)) {
                    pos += block
                    skipBlocks()
                    return
                }
                val incoming = code
                var top = 0
                if (code == next) {
                    stack[top++] = first.toByte()
                    code = old
                }
                while (code >= clear + 2) {
                    stack[top++] = suffix[code]
                    code = prefix[code]
                }
                first = suffix[code].toInt() and 255
                put(first)
                while (top > 0) put(stack[--top].toInt() and 255)
                if (old >= 0 && next < 4096) {
                    prefix[next] = old
                    suffix[next] = first.toByte()
                    next++
                    if (next == 1 shl size && size < 12) size++
                }
                old = incoming
            }
        }
    }
}
