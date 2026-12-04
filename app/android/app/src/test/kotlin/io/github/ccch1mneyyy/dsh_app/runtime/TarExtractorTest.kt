package io.github.ccch1mneyyy.dsh_app.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption

class TarExtractorTest {
    @Test fun zeroPagesBecomeHolesWithoutChangingContentOrLength() {
        // Zero pages inside and across the 64 KiB copy chunk, a page that is zero but for its last
        // byte; one file ends in an unaligned tail, the other in a run of zero pages.
        val unaligned = ByteArray(3 * 65_536 + 12_345).also { it[5_000] = 1; it[65_536 + 4_095] = 2; it[131_072 + 7] = 3 }
        val trailing = ByteArray(3 * 65_536 + 8_192).also { it[70_000] = 4 }
        val tar = entry("a", unaligned) + entry("b", trailing) + ByteArray(1024)
        val dir = Files.createTempDirectory("tar-test").toFile()
        try {
            TarExtractor(dir) {}.extractDecoded(ByteArrayInputStream(tar))
            assertArrayEquals(unaligned, File(dir, "a").readBytes())
            assertArrayEquals(trailing, File(dir, "b").readBytes())
            // On Linux (CI, GNU stat): b's two non-zero pages are all that is allocated.
            if (System.getProperty("os.name") == "Linux") {
                val blocks = ProcessBuilder("/usr/bin/stat", "-c", "%b", File(dir, "b").path).start()
                    .inputStream.bufferedReader().readText().trim().toLong()
                assertTrue("$blocks blocks", blocks * 512 <= 4 * 4096)
            }
        } finally {
            dir.deleteRecursively()
        }
    }


    @Test fun zeroLengthBulkReadsStillMakeProgress() {
        val payload = "zero-read-regression".toByteArray()
        val tar = entry("payload", payload) + ByteArray(1024)
        val zeroBulkReads = object : FilterInputStream(ByteArrayInputStream(tar)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        val dir = Files.createTempDirectory("tar-zero-read").toFile()
        try {
            TarExtractor(dir) {}.extractDecoded(zeroBulkReads)
            assertArrayEquals(payload, File(dir, "payload").readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }


    @Test fun negativeTarEntrySizeIsRejected() {
        val header = ByteArray(512)
        "bad".toByteArray().copyInto(header, 0)
        "-1".toByteArray().copyInto(header, 124)
        header[156] = '0'.code.toByte()
        val dir = Files.createTempDirectory("tar-negative-size").toFile()
        try {
            try {
                TarExtractor(dir) {}.extractDecoded(ByteArrayInputStream(header + ByteArray(1024)))
                throw AssertionError("negative tar size should be rejected")
            } catch (_: IOException) {
                // Expected: malformed sizes must not reach copy/skip arithmetic.
            }
        } finally {
            dir.deleteRecursively()
        }
    }


    @Test fun hardlinkDoesNotReadThroughSymlinkSource() {
        val dir = Files.createTempDirectory("tar-hardlink-symlink").toFile()
        val outside = Files.createTempFile("tar-outside", ".txt")
        try {
            Files.write(outside, "outside-secret".toByteArray())
            Files.createSymbolicLink(File(dir, "link").toPath(), outside)
            val header = ByteArray(512)
            "copied".toByteArray().copyInto(header, 0)
            "0000644\u0000".toByteArray().copyInto(header, 100)
            header[156] = '1'.code.toByte()
            "link".toByteArray().copyInto(header, 157)
            "ustar\u0000".toByteArray().copyInto(header, 257)
            TarExtractor(dir) {}.extractDecoded(ByteArrayInputStream(header + ByteArray(1024)))
            assertTrue(!File(dir, "copied").exists())
            assertTrue(Files.isSymbolicLink(File(dir, "link").toPath()))
        } finally {
            dir.deleteRecursively()
            Files.deleteIfExists(outside)
        }
    }


    @Test fun malformedPaxRecordLengthIsRejected() {
        val payload = "999 path=escape\n".toByteArray()
        val header = ByteArray(512)
        "PaxHeader".toByteArray().copyInto(header, 0)
        "%011o\u0000".format(payload.size).toByteArray().copyInto(header, 124)
        header[156] = 'x'.code.toByte()
        val tar = header + payload + ByteArray((512 - payload.size % 512) % 512) + ByteArray(1024)
        val dir = Files.createTempDirectory("tar-bad-pax").toFile()
        try {
            try {
                TarExtractor(dir) {}.extractDecoded(ByteArrayInputStream(tar))
                throw AssertionError("out-of-bounds pax record must be rejected")
            } catch (_: IOException) {
                // Expected: record length cannot extend beyond its pax header.
            }
        } finally {
            dir.deleteRecursively()
        }
    }


    @Test fun rejectsTerminalParentTraversalWithoutTouchingRoot() {
        val dir = Files.createTempDirectory("tar-parent-traversal").toFile()
        val sentinel = File(dir, "keep.txt").apply { writeText("keep") }
        try {
            val header = ByteArray(512)
            "nested/..".toByteArray().copyInto(header, 0)
            "0000644\u0000".toByteArray().copyInto(header, 100)
            "%011o\u0000".format(4).toByteArray().copyInto(header, 124)
            header[156] = '0'.code.toByte()
            "ustar\u0000".toByteArray().copyInto(header, 257)
            val payload = "evil".toByteArray()
            val tar = header + payload + ByteArray(508) + ByteArray(1024)
            TarExtractor(dir) {}.extractDecoded(ByteArrayInputStream(tar))
            assertTrue("root sentinel must survive", sentinel.readText() == "keep")
        } finally {
            dir.deleteRecursively()
        }
    }


    @Test fun directoryEntryReplacesSymlinkInsteadOfFollowingIt() {
        val dir = Files.createTempDirectory("tar-dir-symlink").toFile()
        val outside = Files.createTempDirectory("tar-outside-dir")
        try {
            Files.createSymbolicLink(File(dir, "link").toPath(), outside)
            val header = ByteArray(512)
            "link".toByteArray().copyInto(header, 0)
            "0000755\u0000".toByteArray().copyInto(header, 100)
            header[156] = '5'.code.toByte()
            "ustar\u0000".toByteArray().copyInto(header, 257)
            TarExtractor(dir) {}.extractDecoded(ByteArrayInputStream(header + ByteArray(1024)))
            assertTrue(File(dir, "link").isDirectory)
            assertTrue(!Files.isSymbolicLink(File(dir, "link").toPath()))
            assertTrue(Files.isDirectory(outside))
        } finally {
            dir.deleteRecursively()
            outside.toFile().deleteRecursively()
        }
    }


    @Test fun archiveEntryCannotTraverseAnEarlierSymlinkToOutsideRoot() {
        val dir = Files.createTempDirectory("tar-symlink-parent").toFile()
        val outside = Files.createTempDirectory("tar-symlink-outside")
        try {
            val linkHeader = ByteArray(512)
            "pivot".toByteArray().copyInto(linkHeader, 0)
            "0000777\\u0000".toByteArray().copyInto(linkHeader, 100)
            linkHeader[156] = '2'.code.toByte()
            outside.toFile().absolutePath.toByteArray().copyInto(linkHeader, 157)
            "ustar\\u0000".toByteArray().copyInto(linkHeader, 257)

            val payload = "must-not-escape".toByteArray()
            val tar = linkHeader + ByteArray(512) + entry("pivot/escape.txt", payload) + ByteArray(1024)
            TarExtractor(dir) {}.extractDecoded(ByteArrayInputStream(tar))

            assertTrue("outside target must not be created", !Files.exists(outside.resolve("escape.txt")))
            assertTrue("archive symlink remains inside the extraction root", Files.isSymbolicLink(File(dir, "pivot").toPath()))
        } finally {
            dir.deleteRecursively()
            outside.toFile().deleteRecursively()
        }
    }

    @Test fun base256SizeOverflowCannotWrapToSmallPositiveValue() {
        val header = ByteArray(512)
        "overflow".toByteArray().copyInto(header, 0)
        header[124] = 0x80.toByte()
        header[127] = 0x01
        header[135] = 0x01
        header[156] = '0'.code.toByte()
        val dir = Files.createTempDirectory("tar-base256-overflow").toFile()
        try {
            try {
                TarExtractor(dir) {}.extractDecoded(ByteArrayInputStream(header + byteArrayOf(0x41) + ByteArray(1023)))
                throw AssertionError("overflowing base-256 size must be rejected")
            } catch (_: IOException) {
                // The 96-bit encoded size must not wrap to a one-byte file.
            }
            assertTrue(!File(dir, "overflow").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun entry(name: String, data: ByteArray): ByteArray {
        val header = ByteArray(512)
        name.toByteArray().copyInto(header, 0)
        "0000644\u0000".toByteArray().copyInto(header, 100)
        "%011o\u0000".format(data.size).toByteArray().copyInto(header, 124)
        header[156] = '0'.code.toByte()
        "ustar\u0000".toByteArray().copyInto(header, 257)
        return header + data + ByteArray((512 - data.size % 512) % 512)
    }
}
