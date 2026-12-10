// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

/**
 * Reads Android's tombstone (tombstone.proto, protobuf): the signal, the abort message, the
 * cause, and every thread's backtrace (crashing thread first) as "#nn pc <rel_pc> <file>
 * (<function>+<offset>) BuildId: <id>".
 */
object BrawlTombstone {
    private class Reader(val b: ByteArray, var p: Int = 0, val end: Int = b.size) {
        fun more() = p < end
        fun varint(): Long {
            var shift = 0; var v = 0L
            while (p < end) {
                val x = b[p++].toInt() and 0xff
                v = v or ((x and 0x7f).toLong() shl shift)
                if (x < 0x80) return v
                shift += 7
            }
            return v
        }
        /** (field, wire type, value or sub-reader) */
        fun next(): Triple<Int, Int, Any> {
            val key = varint().toInt()
            val field = key ushr 3; val wire = key and 7
            return when (wire) {
                0 -> Triple(field, wire, varint())
                1 -> { val v = (0 until 8).fold(0L) { acc, i -> acc or ((b[p + i].toLong() and 0xff) shl (8 * i)) }; p += 8; Triple(field, wire, v) }
                2 -> { val len = varint().toInt(); val r = Reader(b, p, p + len); p += len; Triple(field, wire, r) }
                5 -> { val v = (0 until 4).fold(0L) { acc, i -> acc or ((b[p + i].toLong() and 0xff) shl (8 * i)) }; p += 4; Triple(field, wire, v) }
                else -> { p = end; Triple(field, wire, 0L) }
            }
        }
        fun string() = String(b, p, end - p, Charsets.UTF_8)
    }

    private fun frame(r: Reader, i: Int): String {
        var relPc = 0L; var fn = ""; var off = 0L; var file = ""; var build = ""
        while (r.more()) {
            val (f, _, v) = r.next()
            when (f) {
                1 -> relPc = v as Long
                4 -> fn = (v as Reader).string()
                5 -> off = v as Long
                6 -> file = (v as Reader).string()
                8 -> build = (v as Reader).string()
            }
        }
        val func = if (fn.isNotEmpty()) " ($fn+$off)" else ""
        return "  #%02d pc %08x  %s%s%s".format(i, relPc, file, func, if (build.isNotEmpty()) " BuildId: $build" else "")
    }

    private fun thread(r: Reader, maxFrames: Int): Pair<Long, String> {
        var id = 0L; var name = ""; val frames = mutableListOf<String>()
        while (r.more()) {
            val (f, _, v) = r.next()
            when (f) {
                1 -> id = v as Long
                2 -> name = (v as Reader).string()
                4 -> frames += frame(v as Reader, frames.size)
            }
        }
        return id to "thread $id '$name'\n" + frames.take(maxFrames).joinToString("\n")
    }

    fun describe(bytes: ByteArray, frames: Int = 48, otherThreads: Int = 12): String = runCatching {
        val r = Reader(bytes)
        var tid = 0L; var abort = ""; var signal = ""; val causes = mutableListOf<String>()
        val threads = mutableMapOf<Long, String>()
        while (r.more()) {
            val (f, _, v) = r.next()
            when (f) {
                6 -> tid = v as Long
                10 -> {
                    val s = v as Reader; var num = 0L; var name = ""; var code = ""; var addr = 0L
                    while (s.more()) {
                        val (sf, _, sv) = s.next()
                        when (sf) {
                            1 -> num = sv as Long
                            2 -> name = (sv as Reader).string()
                            4 -> code = (sv as Reader).string()
                            9 -> addr = sv as Long
                        }
                    }
                    signal = "signal $num ($name), code $code, fault addr 0x%x".format(addr)
                }
                14 -> abort = (v as Reader).string()
                15 -> {
                    val c = v as Reader
                    while (c.more()) { val (cf, _, cv) = c.next(); if (cf == 1) causes += (cv as Reader).string() }
                }
                16 -> {
                    // map<uint32, Thread>: an entry with key 1 and value 2
                    val e = v as Reader
                    while (e.more()) {
                        val (ef, _, ev) = e.next()
                        if (ef == 2) { val (id, text) = thread(ev as Reader, frames); threads[id] = text }
                    }
                }
            }
        }
        buildString {
            appendLine(signal)
            if (abort.isNotEmpty()) appendLine("Abort message: $abort")
            causes.forEach { appendLine("Cause: $it") }
            appendLine("Crashing thread:")
            appendLine(threads[tid] ?: "(not found)")
            threads.filterKeys { it != tid }.values.take(otherThreads).forEach { appendLine(); appendLine(it) }
        }
    }.getOrElse { "(could not read the tombstone: $it)" }
}
