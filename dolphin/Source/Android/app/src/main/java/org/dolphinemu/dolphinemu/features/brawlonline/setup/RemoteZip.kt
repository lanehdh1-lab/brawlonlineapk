// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline.setup

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

class ZipEntryInfo(
    val name: String,
    val method: Int,
    val compressedSize: Long,
    val size: Long,
    val crc32: Long,
    val localHeaderOffset: Long,
)

class SetupCancelled : IOException("Cancelled")

/**
 * A zip file on a web server that supports range requests (a GitHub release asset does): reads its
 * central directory and extracts single entries, so Project+'s 1.85 GB release is not downloaded
 * for the 2 GB of files that are taken out of it (launcher/src/dolphin/brawlback/remote_zip.ts).
 */
class RemoteZip(private val url: String) {
    var totalSize = 0L
        private set

    /** Reads the central directory: every entry by name. */
    fun entries(): Map<String, ZipEntryInfo> {
        totalSize = probeSize()
        val tailLength = minOf(totalSize, 70_000L).toInt()
        val tail = readFully(totalSize - tailLength, tailLength.toLong())
        val eocd = findSignature(tail, 0x06054b50, tail.size - 22)
        if (eocd < 0)
            throw IOException("The Project+ download is not a zip file.")
        var count = le16(tail, eocd + 10).toLong()
        var cdSize = le32(tail, eocd + 12)
        var cdOffset = le32(tail, eocd + 16)
        if (count == 0xFFFFL || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
            // Zip64: the locator sits just before the end record and names the zip64 end record.
            val locator = eocd - 20
            if (locator < 0 || le32(tail, locator) != 0x07064b50L)
                throw IOException("The Project+ zip's directory is damaged.")
            val record = readFully(le64(tail, locator + 8), 56)
            if (le32(record, 0) != 0x06064b50L)
                throw IOException("The Project+ zip's directory is damaged.")
            count = le64(record, 32)
            cdSize = le64(record, 40)
            cdOffset = le64(record, 48)
        }
        if (cdSize > 256L * 1024 * 1024)
            throw IOException("The Project+ zip's directory is too large.")
        val cd = readFully(cdOffset, cdSize)
        val result = LinkedHashMap<String, ZipEntryInfo>()
        var p = 0
        var seen = 0L
        while (seen < count && p + 46 <= cd.size && le32(cd, p) == 0x02014b50L) {
            val method = le16(cd, p + 10)
            var crc = le32(cd, p + 16)
            var compressed = le32(cd, p + 20)
            var size = le32(cd, p + 24)
            val nameLength = le16(cd, p + 28)
            val extraLength = le16(cd, p + 30)
            val commentLength = le16(cd, p + 32)
            var offset = le32(cd, p + 42)
            val name = String(cd, p + 46, nameLength, Charsets.UTF_8)
            if (size == 0xFFFFFFFFL || compressed == 0xFFFFFFFFL || offset == 0xFFFFFFFFL) {
                var e = p + 46 + nameLength
                val end = e + extraLength
                while (e + 4 <= end) {
                    val id = le16(cd, e)
                    val length = le16(cd, e + 2)
                    if (id == 1) {
                        var q = e + 4
                        if (size == 0xFFFFFFFFL) { size = le64(cd, q); q += 8 }
                        if (compressed == 0xFFFFFFFFL) { compressed = le64(cd, q); q += 8 }
                        if (offset == 0xFFFFFFFFL) { offset = le64(cd, q) }
                    }
                    e += 4 + length
                }
            }
            result[name] = ZipEntryInfo(name, method, compressed, size, crc, offset)
            p += 46 + nameLength + extraLength + commentLength
            seen++
        }
        return result
    }

    /**
     * Extracts [entry] to [target] (written to a `.part` file first). Checks its size and CRC-32.
     * [onBytes] gets the bytes written since its last call; [cancelled] is polled while copying.
     */
    fun extract(entry: ZipEntryInfo, target: File, cancelled: () -> Boolean, onBytes: (Long) -> Unit) {
        if (entry.method != 0 && entry.method != 8)
            throw IOException("${entry.name} uses a zip method this app cannot read (${entry.method}).")
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, target.name + ".part")
        // A finished download whose last step (the rename) failed last time: check it and reuse it.
        if (part.isFile && part.length() == entry.size && crcOf(part, cancelled) == entry.crc32) {
            onBytes(entry.size)
            moveInto(part, target)
            return
        }
        val header = readFully(entry.localHeaderOffset, 30)
        if (le32(header, 0) != 0x04034b50L)
            throw IOException("The Project+ zip's entry for ${entry.name} is damaged.")
        val dataStart = entry.localHeaderOffset + 30 + le16(header, 26) + le16(header, 28)
        val compressed = RangeInputStream(dataStart, dataStart + entry.compressedSize - 1)
        val source: InputStream =
            if (entry.method == 8) InflaterInputStream(compressed, Inflater(true), 64 * 1024) else compressed
        val crc = CRC32()
        var written = 0L
        try {
            FileOutputStream(part).use { out ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    if (cancelled())
                        throw SetupCancelled()
                    val n = source.read(buffer)
                    if (n < 0)
                        break
                    out.write(buffer, 0, n)
                    crc.update(buffer, 0, n)
                    written += n
                    onBytes(n.toLong())
                }
                out.fd.sync()
            }
        } catch (e: Exception) {
            part.delete()
            throw e
        } finally {
            runCatching { source.close() }
        }
        if (written != entry.size || crc.value != entry.crc32) {
            part.delete()
            throw IOException("${entry.name} did not download correctly (size or checksum differs). Try again.")
        }
        moveInto(part, target)
    }

    private fun crcOf(file: File, cancelled: () -> Boolean): Long {
        val crc = CRC32()
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                if (cancelled())
                    throw SetupCancelled()
                val n = input.read(buffer)
                if (n < 0)
                    break
                crc.update(buffer, 0, n)
            }
        }
        return crc.value
    }

    /** Puts the finished download in place: a rename, or a copy where the storage refuses to rename. */
    private fun moveInto(part: File, target: File) {
        target.delete()
        if (target.exists())
            throw IOException("Could not replace ${target.name}: the old file cannot be deleted.")
        if (part.renameTo(target))
            return
        try {
            part.inputStream().use { input ->
                FileOutputStream(target).use { out ->
                    input.copyTo(out, 1024 * 1024)
                    out.fd.sync()
                }
            }
            if (target.length() != part.length())
                throw IOException("the copy is ${target.length()} bytes, expected ${part.length()}")
        } catch (e: Exception) {
            target.delete()
            throw IOException("Could not write ${target.name}: ${e.message ?: e.javaClass.simpleName}")
        }
        part.delete()
    }

    /** Total size, from a one-byte range request (the server answers `Content-Range: bytes 0-0/total`). */
    private fun probeSize(): Long {
        val conn = open(0, 0)
        try {
            val range = conn.getHeaderField("Content-Range")
                ?: throw IOException("The download server does not support range requests.")
            return range.substringAfter('/').trim().toLongOrNull()
                ?: throw IOException("The download server sent an unreadable size.")
        } finally {
            conn.disconnect()
        }
    }

    private fun readFully(start: Long, length: Long): ByteArray {
        if (length <= 0)
            return ByteArray(0)
        val out = ByteArray(length.toInt())
        RangeInputStream(start, start + length - 1).use { input ->
            var read = 0
            while (read < out.size) {
                val n = input.read(out, read, out.size - read)
                if (n < 0)
                    throw IOException("The download ended early.")
                read += n
            }
        }
        return out
    }

    private fun open(start: Long, endInclusive: Long): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Range", "bytes=$start-$endInclusive")
        conn.setRequestProperty("User-Agent", "BrawlOnlineAndroid")
        conn.setRequestProperty("Accept-Encoding", "identity")
        if (conn.responseCode != 206)
            throw IOException("The download server answered ${conn.responseCode} (expected a partial download).")
        return conn
    }

    /** A byte range of the file as a stream; a dropped connection continues where it stopped. */
    private inner class RangeInputStream(start: Long, private val endInclusive: Long) : InputStream() {
        private var position = start
        private var conn: HttpURLConnection? = null
        private var stream: InputStream? = null

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position > endInclusive)
                return -1
            var failures = 0
            while (true) {
                try {
                    val s = stream ?: openStream()
                    val n = s.read(buffer, offset, length)
                    if (n < 0)
                        throw IOException("The download ended early.")
                    position += n
                    return n
                } catch (e: IOException) {
                    closeQuietly()
                    if (++failures > RETRIES)
                        throw e
                    Thread.sleep(1000L * failures)
                }
            }
        }

        private fun openStream(): InputStream {
            val c = open(position, endInclusive)
            conn = c
            return c.inputStream.also { stream = it }
        }

        private fun closeQuietly() {
            runCatching { stream?.close() }
            runCatching { conn?.disconnect() }
            stream = null
            conn = null
        }

        override fun close() = closeQuietly()
    }

    private companion object {
        const val RETRIES = 6

        fun findSignature(b: ByteArray, signature: Int, from: Int): Int {
            var i = from
            while (i >= 0) {
                if (le32(b, i) == signature.toLong() and 0xFFFFFFFFL)
                    return i
                i--
            }
            return -1
        }

        fun le16(b: ByteArray, o: Int): Int = ByteBuffer.wrap(b, o, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        fun le32(b: ByteArray, o: Int): Long = ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        fun le64(b: ByteArray, o: Int): Long = ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).long
    }
}
