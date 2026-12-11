package com.airtone.protocol

import java.io.ByteArrayOutputStream

/**
 * Apple's binary property list, the body of every AirPlay 2 SETUP and of
 * `GET /info`. Covers what those carry: dictionaries with string keys, arrays,
 * strings, integers, booleans, data and reals. Dates decode as seconds since
 * 2001; anything else decodes as null.
 */
object BinaryPlist {

    fun encode(root: Any?): ByteArray {
        val objects = ArrayList<Any?>()
        val children = ArrayList<IntArray?>()
        flatten(root, objects, children)
        val refSize = byteWidth(objects.size.toLong())

        val body = ByteArrayOutputStream()
        body.write(MAGIC)
        val offsets = LongArray(objects.size)
        for ((i, obj) in objects.withIndex()) {
            offsets[i] = body.size().toLong()
            writeObject(obj, body, refSize, children[i])
        }

        val tableOffset = body.size().toLong()
        val offsetSize = byteWidth(tableOffset)
        offsets.forEach { writeBe(body, it, offsetSize) }

        repeat(6) { body.write(0) }
        body.write(offsetSize)
        body.write(refSize)
        writeBe(body, objects.size.toLong(), 8)
        writeBe(body, 0, 8)
        writeBe(body, tableOffset, 8)
        return body.toByteArray()
    }

    fun decode(data: ByteArray): Any? {
        require(data.size >= 40 && String(data, 0, 8, Charsets.US_ASCII) == "bplist00") { "not a binary plist" }
        val t = data.size - 32
        val offsetSize = data[t + 6].toInt() and 0xff
        val refSize = data[t + 7].toInt() and 0xff
        require(offsetSize in 1..8 && refSize in 1..8) { "invalid plist trailer" }
        val countRaw = readBe(data, t + 8, 8)
        val topRaw = readBe(data, t + 16, 8)
        val tableOffsetRaw = readBe(data, t + 24, 8)
        require(countRaw >= 0 && countRaw <= Int.MAX_VALUE / maxOf(1, offsetSize)) { "invalid plist object count" }
        val count = countRaw.toInt()
        if (count == 0) return null
        require(topRaw in 0 until count) { "invalid plist root ref" }
        require(tableOffsetRaw in 8L..t.toLong() && tableOffsetRaw + count.toLong() * offsetSize <= t.toLong()) {
            "invalid plist offset table"
        }
        val tableOffset = tableOffsetRaw.toInt()
        val offsets = IntArray(count) {
            val offset = readBe(data, tableOffset + it * offsetSize, offsetSize)
            require(offset in 8L until tableOffset.toLong()) { "invalid plist object offset" }
            offset.toInt()
        }
        return Reader(data, offsets, refSize).read(topRaw.toInt(), 0)
    }

    // -- encoding --------------------------------------------------------------

    /** Appends [value] and everything under it; records each container's child indices. */
    private fun flatten(value: Any?, objects: MutableList<Any?>, children: MutableList<IntArray?>): Int {
        val index = objects.size
        objects.add(value)
        children.add(null)
        children[index] = when (value) {
            is Map<*, *> -> {
                val keys = value.keys.map { flatten(it as String, objects, children) }
                val values = value.values.map { flatten(it, objects, children) }
                (keys + values).toIntArray()
            }
            is List<*> -> value.map { flatten(it, objects, children) }.toIntArray()
            else -> null
        }
        return index
    }

    private fun writeObject(obj: Any?, out: ByteArrayOutputStream, refSize: Int, refs: IntArray?) {
        when (obj) {
            null -> out.write(0x00)
            is Boolean -> out.write(if (obj) 0x09 else 0x08)
            is Int, is Long, is Short, is Byte -> writeInt(out, (obj as Number).toLong())
            is Float, is Double -> {
                out.write(0x23)
                writeBe(out, java.lang.Double.doubleToRawLongBits((obj as Number).toDouble()), 8)
            }
            is ByteArray -> {
                writeMarker(out, 0x40, obj.size)
                out.write(obj)
            }
            is String -> {
                if (obj.all { it.code < 0x80 }) {
                    writeMarker(out, 0x50, obj.length)
                    out.write(obj.toByteArray(Charsets.US_ASCII))
                } else {
                    writeMarker(out, 0x60, obj.length)
                    out.write(obj.toByteArray(Charsets.UTF_16BE))
                }
            }
            is List<*> -> {
                writeMarker(out, 0xA0, obj.size)
                refs!!.forEach { writeBe(out, it.toLong(), refSize) }
            }
            is Map<*, *> -> {
                writeMarker(out, 0xD0, obj.size)
                refs!!.forEach { writeBe(out, it.toLong(), refSize) }
            }
            else -> throw IllegalArgumentException("cannot encode ${obj::class.simpleName} in a plist")
        }
    }

    private fun writeMarker(out: ByteArrayOutputStream, type: Int, length: Int) {
        if (length < 15) {
            out.write(type or length)
        } else {
            out.write(type or 0x0F)
            writeInt(out, length.toLong())
        }
    }

    private fun writeInt(out: ByteArrayOutputStream, v: Long) {
        when {
            v in 0..0xFF -> { out.write(0x10); writeBe(out, v, 1) }
            v in 0..0xFFFF -> { out.write(0x11); writeBe(out, v, 2) }
            v in 0..0xFFFFFFFFL -> { out.write(0x12); writeBe(out, v, 4) }
            else -> { out.write(0x13); writeBe(out, v, 8) }
        }
    }

    private fun byteWidth(max: Long): Int = when {
        max < 0x100 -> 1
        max < 0x10000 -> 2
        max < 0x100000000L -> 4
        else -> 8
    }

    private fun writeBe(out: ByteArrayOutputStream, v: Long, width: Int) {
        for (i in width - 1 downTo 0) out.write((v ushr (8 * i)).toInt() and 0xff)
    }

    // -- decoding --------------------------------------------------------------

    private class Reader(val data: ByteArray, val offsets: IntArray, val refSize: Int) {
        fun read(ref: Int, depth: Int): Any? {
            require(depth < 64) { "plist nested too deeply" }
            require(ref in offsets.indices) { "invalid plist ref $ref" }
            var p = offsets[ref]
            val marker = data[p++].toInt() and 0xff
            val type = marker ushr 4
            val info = marker and 0x0F
            fun length(): Int {
                if (info != 0x0F) return info
                val intMarker = data[p++].toInt() and 0xff
                val width = 1 shl (intMarker and 0x0F)
                return readBe(data, p, width).toInt().also { p += width }
            }
            return when (type) {
                0x0 -> when (info) { 0x8 -> false; 0x9 -> true; else -> null }
                // Widths up to 8 are two's complement at 8 and unsigned below;
                // a 16-byte integer keeps its low 64 bits.
                0x1 -> { val width = 1 shl info; readBe(data, p + maxOf(0, width - 8), minOf(width, 8)) }
                0x2 -> if (info == 2) java.lang.Float.intBitsToFloat(readBe(data, p, 4).toInt()).toDouble()
                else java.lang.Double.longBitsToDouble(readBe(data, p, 8))
                0x3 -> java.lang.Double.longBitsToDouble(readBe(data, p, 8))
                0x4 -> { val n = length(); data.copyOfRange(p, p + n) }
                0x5 -> { val n = length(); String(data, p, n, Charsets.US_ASCII) }
                0x6 -> { val n = length(); String(data, p, n * 2, Charsets.UTF_16BE) }
                0x7 -> { val n = length(); String(data, p, n, Charsets.UTF_8) }
                0xA -> {
                    val n = length()
                    List(n) { read(readBe(data, p + it * refSize, refSize).toInt(), depth + 1) }
                }
                0xD -> {
                    val n = length()
                    val map = LinkedHashMap<String, Any?>()
                    for (i in 0 until n) {
                        val key = read(readBe(data, p + i * refSize, refSize).toInt(), depth + 1)
                        val value = read(readBe(data, p + (n + i) * refSize, refSize).toInt(), depth + 1)
                        map[key.toString()] = value
                    }
                    map
                }
                else -> null
            }
        }
    }

    private val MAGIC = "bplist00".toByteArray(Charsets.US_ASCII)

    private fun readBe(data: ByteArray, offset: Int, width: Int): Long {
        var v = 0L
        for (i in 0 until width) v = (v shl 8) or (data[offset + i].toLong() and 0xff)
        return v
    }
}
