package dev.hivens.libnotify

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldEndWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.slf4j.LoggerFactory
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * The file an icon becomes, which both the freedesktop and the Windows backend
 * hand to the platform. Runs everywhere, since both of them do.
 */
class IconFilesTest {

    private val icons = IconFiles(LoggerFactory.getLogger("libnotify.test"))

    private fun fileFor(bytes: ByteArray): Path =
        Path.of(URI.create(icons.uriFor(bytes) ?: error("no file was written")))

    @Test
    fun `the file holds the bytes it was given, untouched`() {
        val bytes = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 7, 7, 7)
        Files.readAllBytes(fileFor(bytes)).toList() shouldBe bytes.toList()
    }

    @Test
    fun `the same bytes are written once and the name says what they are`() {
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1)
        val first = fileFor(png)
        fileFor(png) shouldBe first
        first.fileName.toString() shouldEndWith ".png"
        Files.list(first.parent).use { it.toList() }.size shouldBe 1
    }

    @Test
    fun `different bytes never share a file`() {
        // A content hash, not a Java hashCode: these two collide on hashCode.
        val a = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 0)
        val b = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), -1, 31)
        a.contentHashCode() shouldBe b.contentHashCode()
        fileFor(a) shouldNotBe fileFor(b)
    }

    @Test
    fun `the extension follows the bytes, so a loader that goes by name reads them`() {
        fun extensionOf(vararg head: Int): String =
            fileFor(head.map { it.toByte() }.toByteArray() + ByteArray(8)).fileName.toString().substringAfterLast('.', "")

        extensionOf(0x89, 'P'.code, 'N'.code, 'G'.code) shouldBe "png"
        extensionOf(0xFF, 0xD8, 0xFF) shouldBe "jpg"
        extensionOf('G'.code, 'I'.code, 'F'.code, '8'.code) shouldBe "gif"
        extensionOf('B'.code, 'M'.code) shouldBe "bmp"
        extensionOf('R'.code, 'I'.code, 'F'.code, 'F'.code) shouldBe "webp"
        extensionOf(0x00, 0x00, 0x01, 0x00) shouldBe "ico"
        fileFor("<svg xmlns=\"x\"/>".toByteArray()).fileName.toString() shouldEndWith ".svg"
        // Nothing recognisable keeps no extension at all, leaving the platform to sniff.
        fileFor(byteArrayOf(4, 2, 4, 2)).fileName.toString().contains('.') shouldBe false
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun `nobody but the user can read an icon`() {
        val file = fileFor(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 2))
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file)) shouldBe "rw-------"
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file.parent)) shouldBe "rwx------"
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `on Linux the bytes stay in the session's tmpfs`() {
        val runtimeDir = System.getenv("XDG_RUNTIME_DIR")
        if (runtimeDir.isNullOrBlank()) return
        fileFor(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 3))
            .startsWith(Path.of(runtimeDir)) shouldBe true
    }
}
