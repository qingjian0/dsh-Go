package io.github.ccch1mneyyy.dsh_app.runtime

import android.system.Os
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.file.LinkOption
import java.nio.file.Files
import java.util.zip.GZIPInputStream
import org.tukaani.xz.XZInputStream

/**
 * Streaming tar extractor for the rootfs bundle (.tar.gz / .tar.xz / .tar).
 *
 * Handles ustar, GNU long names ('L'/'K') and pax headers ('x'); restores modes and
 * symlinks; turns hardlinks into copies (no hardlinks across app storage needed).
 * Device nodes and FIFOs are skipped: proot binds the host /dev instead.
 */
class TarExtractor(
    private val root: File,
    private val onProgress: (compressedRead: Long) -> Unit,
) {
    private class CountingStream(input: InputStream, private val onRead: (Long) -> Unit) : FilterInputStream(input) {
        var count = 0L
            private set

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) advance(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) advance(n.toLong())
            return n
        }

        private fun advance(n: Long) {
            count += n
            onRead(count)
        }
    }

    private class ProgressInputStream(input: InputStream) : FilterInputStream(input) {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val count = super.read(buffer, offset, length)
            if (count != 0) return count
            val one = super.read()
            if (one < 0) return -1
            buffer[offset] = one.toByte()
            return 1
        }
    }

    private val rootCanonical: String = root.canonicalPath
    private val deferredDirModes = ArrayList<Pair<File, Int>>()
    private val copyBuffer = ByteArray(1 shl 16)

    fun extract(raw: InputStream, fileName: String) {
        val counting = CountingStream(raw.buffered(1 shl 16), onProgress)
        val decoded: InputStream = when {
            fileName.endsWith(".gz") || fileName.endsWith(".tgz") -> GZIPInputStream(counting, 1 shl 16)
            fileName.endsWith(".xz") -> XZInputStream(counting)
            else -> counting
        }
        extractDecoded(decoded)
    }

    fun extractDecoded(decoded: InputStream) {
        ProgressInputStream(decoded).buffered(1 shl 16).use {
            readArchive(it)
            // Consume the tar's trailing padding so the whole compressed asset is read
            // (callers may be hashing the raw stream).
            while (readSome(it, copyBuffer, 0, copyBuffer.size) >= 0) {}
        }
        // Directory modes last, so read-only directories can still be populated.
        for ((dir, mode) in deferredDirModes.asReversed()) chmod(dir, mode)
    }

    private fun readArchive(input: InputStream) {
        val header = ByteArray(BLOCK)
        var longName: String? = null
        var longLink: String? = null
        var paxPath: String? = null
        var paxLink: String? = null
        var paxSize: Long? = null
        var zeroBlocks = 0
        while (true) {
            if (!readFully(input, header)) break
            if (header.all { it.toInt() == 0 }) {
                if (++zeroBlocks >= 2) break
                continue
            }
            zeroBlocks = 0
            val type = header[156].toInt().toChar()
            var size = paxSize ?: parseNumber(header, 124, 12)
            if (size < 0) throw IOException("negative tar entry size")
            when (type) {
                'L' -> { longName = readString(input, size); continue }
                'K' -> { longLink = readString(input, size); continue }
                'x' -> {
                    val pax = parsePax(readString(input, size))
                    paxPath = pax["path"]
                    paxLink = pax["linkpath"]
                    paxSize = pax["size"]?.toLongOrNull()
                        ?: if (pax.containsKey("size")) throw IOException("invalid pax size") else null
                    if (paxSize != null && paxSize < 0) throw IOException("negative pax size")
                    continue
                }
                'g' -> { skip(input, padded(size)); continue }
            }
            val name = paxPath ?: longName ?: headerName(header)
            val link = paxLink ?: longLink ?: cString(header, 157, 100)
            longName = null; longLink = null; paxPath = null; paxLink = null; paxSize = null
            val mode = parseNumber(header, 100, 8).toInt() and 0xFFF
            val target = resolve(name)
            if (target == null) {
                skip(input, padded(size))
                continue
            }
            when (type) {
                '5' -> {
                    // mkdirs() follows a final-component symlink; remove it first so a
                    // directory header cannot chmod or otherwise act on an external target.
                    if (isSymlink(target)) deleteIfExists(target)
                    target.mkdirs()
                    deferredDirModes += target to (if (mode == 0) 0x1ED else mode) // 0755
                }
                '2' -> {
                    target.parentFile?.mkdirs()
                    deleteIfExists(target)
                    Files.createSymbolicLink(target.toPath(), File(link).toPath())
                }
                '1' -> {
                    val source = resolve(link)
                    target.parentFile?.mkdirs()
                    deleteIfExists(target)
                    if (source != null && Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        FileInputStream(source).use { src -> FileOutputStream(target).use { src.copyTo(it, 1 shl 16) } }
                        chmod(target, mode)
                    }
                }
                '0', '\u0000', '7' -> {
                    target.parentFile?.mkdirs()
                    deleteIfExists(target)
                    FileOutputStream(target).use { out -> copyExactly(input, out, size) }
                    skip(input, padded(size) - size)
                    chmod(target, if (mode == 0) 0x1A4 else mode) // 0644
                    size = 0
                    continue
                }
                else -> Unit // '3' char dev, '4' block dev, '6' FIFO: skipped
            }
            skip(input, padded(size))
        }
    }

    /** Maps an archive path to a file under [root]; rejects paths escaping it. */
    private fun resolve(name: String): File? {
        val clean = name.trimStart('/').removePrefix("./").trimEnd('/')
        if (clean.isEmpty() || clean == ".") return null
        // Checking only the parent is insufficient for terminal segments such as "dir/..":
        // their parent may be inside root while the target itself resolves to root or above.
        if (clean.split('/').any { it == ".." }) return null
        val file = File(root, clean)
        val parentCanonical = file.parentFile?.canonicalPath ?: return null
        if (parentCanonical != rootCanonical && !parentCanonical.startsWith("$rootCanonical/")) return null
        return file
    }

    private fun deleteIfExists(file: File) {
        try {
            if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return
            if (file.isDirectory && !isSymlink(file)) file.deleteRecursively() else file.delete()
        } catch (_: Exception) {
            // Best effort: extraction will fail on the subsequent write if removal was required.
        }
    }

    private fun isSymlink(file: File): Boolean = try {
        android.system.OsConstants.S_ISLNK(Os.lstat(file.path).st_mode)
    } catch (_: Exception) {
        Files.isSymbolicLink(file.toPath())
    }

    private fun chmod(file: File, mode: Int) {
        try {
            Os.chmod(file.path, mode)
        } catch (_: Exception) {
        }
    }

    private fun headerName(h: ByteArray): String {
        val name = cString(h, 0, 100)
        val magic = String(h, 257, 5, Charsets.US_ASCII)
        val prefix = if (magic == "ustar") cString(h, 345, 155) else ""
        return if (prefix.isNotEmpty()) "$prefix/$name" else name
    }

    private fun cString(h: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && h[end].toInt() != 0) end++
        return String(h, off, end - off, Charsets.UTF_8)
    }

    private fun parseNumber(h: ByteArray, off: Int, len: Int): Long {
        if (h[off].toInt() and 0x80 != 0) { // GNU base-256
            // Base-256 fields are signed. Keep the value in BigInteger until its
            // representability as a non-negative Long has been established.
            if (h[off].toInt() and 0x40 != 0) throw IOException("negative tar numeric field")
            val encoded = h.copyOfRange(off, off + len)
            encoded[0] = (encoded[0].toInt() and 0x7F).toByte()
            val value = BigInteger(1, encoded)
            if (value > BigInteger.valueOf(Long.MAX_VALUE)) {
                throw IOException("tar numeric field overflow")
            }
            return value.toLong()
        }
        val s = cString(h, off, len).trim()
        if (s.isEmpty()) return 0
        return try {
            s.toLong(8)
        } catch (_: NumberFormatException) {
            throw IOException("invalid tar octal field")
        }
    }

    private fun parsePax(text: String): Map<String, String> {
        val out = HashMap<String, String>()
        val bytes = text.toByteArray(Charsets.UTF_8)
        var offset = 0
        while (offset < bytes.size) {
            var space = offset
            while (space < bytes.size && bytes[space] != ' '.code.toByte()) space++
            if (space == bytes.size) throw IOException("malformed pax record length")
            val lengthText = String(bytes, offset, space - offset, Charsets.US_ASCII)
            if (lengthText.isEmpty() || lengthText.any { it !in '0'..'9' }) {
                throw IOException("malformed pax record length")
            }
            val recordLength = lengthText.toIntOrNull()
                ?: throw IOException("pax record length overflow")
            val prefixLength = space - offset + 1
            if (recordLength < prefixLength + 2 || recordLength > bytes.size - offset) {
                throw IOException("pax record length out of bounds")
            }
            val recordEnd = offset + recordLength
            if (bytes[recordEnd - 1] != '\n'.code.toByte()) {
                throw IOException("pax record missing newline")
            }
            val contentStart = space + 1
            val contentLength = recordEnd - contentStart - 1
            val record = String(bytes, contentStart, contentLength, Charsets.UTF_8)
            val equals = record.indexOf('=')
            if (equals <= 0) throw IOException("malformed pax key/value")
            out[record.substring(0, equals)] = record.substring(equals + 1)
            offset = recordEnd
        }
        return out
    }

    private fun readString(input: InputStream, size: Long): String {
        if (size < 0 || size > MAX_METADATA_SIZE) throw IOException("invalid tar metadata size: $size")
        val buf = ByteArray(size.toInt())
        if (!readFully(input, buf)) throw IOException("truncated tar header data")
        skip(input, padded(size) - size)
        var end = buf.size
        while (end > 0 && buf[end - 1].toInt() == 0) end--
        return String(buf, 0, end, Charsets.UTF_8)
    }

    /** Writes [size] bytes; file-aligned 4 KiB runs of zeros (the blanked DWARF in node and ORT) become holes. */
    private fun copyExactly(input: InputStream, out: FileOutputStream, size: Long) {
        val buf = copyBuffer
        val channel = out.channel
        var left = size
        while (left > 0) {
            val len = minOf(buf.size.toLong(), left).toInt()
            if (!readFully(input, buf, len)) throw IOException("truncated tar entry")
            var written = 0
            var block = 0
            while (block + PAGE <= len) {
                if (zeros(buf, block)) {
                    if (block > written) out.write(buf, written, block - written)
                    channel.position(channel.position() + PAGE)
                    written = block + PAGE
                }
                block += PAGE
            }
            if (len > written) out.write(buf, written, len - written)
            left -= len
        }
        if (channel.size() < size) channel.write(ByteBuffer.wrap(ByteArray(1)), size - 1) // trailing hole
    }

    private fun zeros(buf: ByteArray, from: Int): Boolean {
        for (i in from until from + PAGE) if (buf[i].toInt() != 0) return false
        return true
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int = buf.size): Boolean {
        var off = 0
        while (off < len) {
            val n = readSome(input, buf, off, len - off)
            if (n < 0) {
                if (off == 0) return false
                throw IOException("truncated tar block")
            }
            off += n
        }
        return true
    }

    /**
     * Some InputStream implementations may return zero for a non-empty read.
     * Force progress with a single-byte read so callers cannot spin forever.
     */
    private fun readSome(input: InputStream, buf: ByteArray, off: Int, len: Int): Int {
        val count = input.read(buf, off, len)
        if (count != 0) return count
        val one = input.read()
        if (one < 0) return -1
        buf[off] = one.toByte()
        return 1
    }

    private fun skip(input: InputStream, n: Long) {
        var left = n
        val buf = copyBuffer
        while (left > 0) {
            val r = readSome(input, buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) throw IOException("truncated tar padding")
            left -= r
        }
    }

    private fun padded(size: Long): Long {
        if (size < 0) throw IOException("negative tar entry size")
        val remainder = size % BLOCK
        if (remainder == 0L) return size
        val padding = BLOCK - remainder
        if (size > Long.MAX_VALUE - padding) throw IOException("tar entry size overflow")
        return size + padding
    }

    companion object {
        private const val BLOCK = 512
        private const val PAGE = 4096
        private const val MAX_METADATA_SIZE = 1 shl 20
    }
}
