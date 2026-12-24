package io.github.kotoriinsky.tsuzuri.capture.engine

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * 把逐帧 ARGB 像素编码为循环播放的 GIF89a。
 *
 * 每帧自带调色板、互不依赖，所以可以先用 [frame] 一帧帧压好，最后再配上时长 [write]：
 * 录制动图时不用把所有画面都留在来源应用的内存里。
 * 不超过 256 色的帧（GIF 来源都是）颜色一个不差；更多颜色的按像素数加权做中值切分，不抖动。
 * alpha < 128 视为透明。
 */
object GifEncoder {
    /** 压好的一帧，还没有时长。 */
    class Frame internal constructor(internal val image: ByteArray, internal val transparent: Int) {
        val size: Int get() = image.size
    }

    fun frame(width: Int, height: Int, pixels: IntArray): Frame {
        require(width in 1..65535 && height in 1..65535) { "尺寸越界" }
        require(pixels.size == width * height) { "帧像素数与尺寸不符" }
        val q = quantize(pixels)
        // 调色板项数只能是 2 的幂；颜色少时用短码，文件更小
        val bits = (32 - (q.palette.size - 1).countLeadingZeroBits()).coerceAtLeast(1)
        val out = ByteArrayOutputStream(pixels.size / 4 + 1024)
        out.write(0x2C)
        short(out, 0); short(out, 0); short(out, width); short(out, height)
        out.write(0x80 or (bits - 1))
        for (i in 0 until (1 shl bits)) {
            val c = q.palette.getOrElse(i) { 0 }
            out.write(c shr 16); out.write(c shr 8); out.write(c)
        }
        lzw(q.indices, maxOf(2, bits), out)
        return Frame(out.toByteArray(), q.transparent)
    }

    fun write(width: Int, height: Int, frames: List<Frame>, delaysMs: List<Int>, out: OutputStream) {
        require(frames.isNotEmpty() && frames.size == delaysMs.size) { "帧与时长数量不一致" }
        header(width, height, out)
        // 时长只能精确到 10 毫秒，按累计值取整，免得误差一帧帧攒起来
        var elapsed = 0L
        frames.forEachIndexed { i, f ->
            val from = centis(elapsed)
            elapsed += delaysMs[i]
            image(f, (centis(elapsed) - from).toInt(), out)
        }
        out.write(0x3B)
    }

    /** 逐帧回调取像素，整段动图不同时驻留内存。 */
    fun encode(width: Int, height: Int, count: Int, frameAt: (Int) -> IntArray, delayAt: (Int) -> Int, out: OutputStream) {
        require(count > 0) { "没有帧" }
        header(width, height, out)
        for (i in 0 until count) image(frame(width, height, frameAt(i)), centis(delayAt(i).toLong()).toInt(), out)
        out.write(0x3B)
    }

    private fun centis(ms: Long) = (ms + 5) / 10

    private fun header(width: Int, height: Int, out: OutputStream) {
        require(width in 1..65535 && height in 1..65535) { "尺寸越界" }
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        short(out, width); short(out, height)
        out.write(0); out.write(0); out.write(0) // 无全局调色板
        out.write(byteArrayOf(0x21, 0xFF.toByte(), 0x0B) + "NETSCAPE2.0".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(3, 1, 0, 0, 0)) // 无限循环
    }

    private fun image(f: Frame, delay: Int, out: OutputStream) {
        // 图形控制扩展：处置方式 2（恢复背景）。时长小于 2 的，多数播放器会改成 10
        out.write(0x21); out.write(0xF9); out.write(4)
        out.write((2 shl 2) or (if (f.transparent >= 0) 1 else 0))
        short(out, delay.coerceIn(2, 65535)); out.write(maxOf(f.transparent, 0)); out.write(0)
        out.write(f.image)
    }

    private fun short(out: OutputStream, v: Int) { out.write(v and 255); out.write(v shr 8 and 255) }

    /** [transparent] 是透明色在 [palette] 里的下标，没有透明像素时为 -1。 */
    internal class Quantized(val palette: IntArray, val indices: ByteArray, val transparent: Int)

    internal fun quantize(pixels: IntArray): Quantized {
        val clear = pixels.any { it ushr 24 < 128 }
        val budget = if (clear) 255 else 256
        val indices = ByteArray(pixels.size)
        val palette = exact(pixels, budget, indices) ?: reduce(pixels, budget, indices)
        if (!clear) return Quantized(palette, indices, -1)
        val at = palette.size
        for (i in pixels.indices) if (pixels[i] ushr 24 < 128) indices[i] = at.toByte()
        return Quantized(palette + 0, indices, at)
    }

    /** 颜色不超过 [budget] 种时原样收进调色板；超过返回 null。 */
    private fun exact(pixels: IntArray, budget: Int, indices: ByteArray): IntArray? {
        val slots = IntArray(1024) // 存 下标 + 1
        val palette = IntArray(budget)
        var count = 0
        var last = -1
        var lastIndex = 0
        for (i in pixels.indices) {
            if (pixels[i] ushr 24 < 128) continue
            val c = pixels[i] and 0xFFFFFF
            if (c != last) {
                var s = c * -1640531527 ushr 22
                while (slots[s] != 0 && palette[slots[s] - 1] != c) s = s + 1 and 1023
                if (slots[s] == 0) {
                    if (count == budget) return null
                    palette[count++] = c
                    slots[s] = count
                }
                last = c
                lastIndex = slots[s] - 1
            }
            indices[i] = lastIndex.toByte()
        }
        return palette.copyOf(count)
    }

    /** 每通道取高 5 位归成格子，按像素数加权中值切分。 */
    private fun reduce(pixels: IntArray, budget: Int, indices: ByteArray): IntArray {
        val count = IntArray(1 shl 15)
        val red = LongArray(1 shl 15); val green = LongArray(1 shl 15); val blue = LongArray(1 shl 15)
        for (p in pixels) {
            if (p ushr 24 < 128) continue
            val k = ColorSet.key(p)
            count[k]++; red[k] += (p shr 16 and 255).toLong(); green[k] += (p shr 8 and 255).toLong(); blue[k] += (p and 255).toLong()
        }
        val cells = count.indices.filter { count[it] > 0 }.toIntArray()
        val boxes = arrayListOf(Box(cells, 0, cells.size, count))
        while (boxes.size < budget) {
            val at = boxes.indices.filter { boxes[it].span > 0 }.maxByOrNull { boxes[it].weight * boxes[it].span } ?: break
            val (a, b) = boxes[at].split(cells, count)
            boxes[at] = a
            boxes += b
        }
        val palette = IntArray(boxes.size) { i ->
            var r = 0L; var g = 0L; var b = 0L
            for (at in boxes[i].from until boxes[i].to) { val k = cells[at]; r += red[k]; g += green[k]; b += blue[k] }
            rgb(r, g, b, boxes[i].weight)
        }
        // 格子不一定离自己那一箱的平均色最近，重新找一遍
        val near = ByteArray(1 shl 15)
        for (k in cells) near[k] = nearest(palette, rgb(red[k], green[k], blue[k], count[k].toLong())).toByte()
        for (i in pixels.indices) if (pixels[i] ushr 24 >= 128) indices[i] = near[ColorSet.key(pixels[i])]
        return palette
    }

    private fun rgb(r: Long, g: Long, b: Long, n: Long) = ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()

    private class Box(cells: IntArray, val from: Int, val to: Int, count: IntArray) {
        val weight: Long = (from until to).sumOf { count[cells[it]].toLong() }
        private val shift: Int
        val span: Int

        init {
            var best = 0
            var bestSpan = -1
            for (s in intArrayOf(10, 5, 0)) {
                var low = 31; var high = 0
                for (i in from until to) { val v = cells[i] shr s and 31; if (v < low) low = v; if (v > high) high = v }
                if (high - low > bestSpan) { bestSpan = high - low; best = s }
            }
            shift = best
            span = bestSpan
        }

        /** 沿最长的通道切成像素数大致相等的两半，每半至少一格。 */
        fun split(cells: IntArray, count: IntArray): Pair<Box, Box> {
            val order = IntArray(to - from) { val k = cells[from + it]; (k shr shift and 31 shl 15) or k }
            order.sort()
            for (i in order.indices) cells[from + i] = order[i] and 0x7FFF
            var mid = from + 1
            var sum = count[cells[from]].toLong()
            while (mid < to - 1 && sum + count[cells[mid]] <= weight / 2) sum += count[cells[mid++]]
            return Box(cells, from, mid, count) to Box(cells, mid, to, count)
        }
    }

    private fun nearest(palette: IntArray, color: Int): Int {
        val r = color shr 16 and 255; val g = color shr 8 and 255; val b = color and 255
        var best = 0; var bestDistance = Int.MAX_VALUE
        for (i in palette.indices) {
            val c = palette[i]
            val dr = (c shr 16 and 255) - r; val dg = (c shr 8 and 255) - g; val db = (c and 255) - b
            val d = 2 * dr * dr + 4 * dg * dg + 3 * db * db
            if (d < bestDistance) { bestDistance = d; best = i; if (d == 0) break }
        }
        return best
    }

    /** 标准 GIF 变长 LZW，码表满 4096 时发清除码。 */
    private fun lzw(indices: ByteArray, minCodeSize: Int, out: OutputStream) {
        out.write(minCodeSize)
        val clear = 1 shl minCodeSize; val end = clear + 1
        val block = ByteArray(255); var blockLength = 0
        var bitBuffer = 0; var bitCount = 0
        fun flushBlock() { if (blockLength > 0) { out.write(blockLength); out.write(block, 0, blockLength); blockLength = 0 } }
        fun emit(code: Int, size: Int) {
            bitBuffer = bitBuffer or (code shl bitCount); bitCount += size
            while (bitCount >= 8) {
                block[blockLength++] = bitBuffer.toByte(); bitBuffer = bitBuffer ushr 8; bitCount -= 8
                if (blockLength == 255) flushBlock()
            }
        }
        // 开放寻址码表：键是「前缀码、下一个下标」，最多 3838 项，装不满一半
        val keys = IntArray(8192) { -1 }
        val codes = IntArray(8192)
        var codeSize = minCodeSize + 1; var next = end + 1
        emit(clear, codeSize)
        var prefix = indices[0].toInt() and 255
        for (i in 1 until indices.size) {
            val k = indices[i].toInt() and 255
            val key = (prefix shl 8) or k
            var s = key * -1640531527 ushr 19
            while (keys[s] != key && keys[s] != -1) s = s + 1 and 8191
            if (keys[s] == key) { prefix = codes[s]; continue }
            emit(prefix, codeSize)
            if (next < 4096) {
                keys[s] = key; codes[s] = next++
                if (next > (1 shl codeSize) && codeSize < 12) codeSize++
            } else {
                emit(clear, codeSize); keys.fill(-1); codeSize = minCodeSize + 1; next = end + 1
            }
            prefix = k
        }
        emit(prefix, codeSize)
        emit(end, codeSize)
        if (bitCount > 0) { block[blockLength++] = bitBuffer.toByte(); if (blockLength == 255) flushBlock() }
        flushBlock()
        out.write(0)
    }
}
