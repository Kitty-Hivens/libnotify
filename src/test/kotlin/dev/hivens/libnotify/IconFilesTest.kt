package dev.hivens.libnotify

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldEndWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.slf4j.LoggerFactory
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.io.TempDir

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
        // Written under another name and renamed, and nothing of that is left.
        Files.list(first.parent).use { files -> files.map { it.fileName.toString() }.filter { it != IconFiles.LOCK_FILE }.toList() } shouldBe
            listOf(first.fileName.toString())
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

    @TempDir
    lateinit var runtimeDir: Path

    /** What the clock of [inRuntimeDir] reads. */
    private var now: Instant = Instant.now()

    private fun inRuntimeDir(): IconFiles =
        IconFiles(LoggerFactory.getLogger("libnotify.test"), clock = { now }) { if (it == "XDG_RUNTIME_DIR") runtimeDir.toString() else null }

    /** A directory another process left, with a lock file nobody holds, made [ageSeconds] ago. */
    private fun leftBehind(name: String, ageSeconds: Long): Path {
        val dir = Files.createDirectory(runtimeDir.resolve(name))
        Files.write(dir.resolve("icon-x.png"), byteArrayOf(1))
        val made = FileTime.from(Instant.now().minusSeconds(ageSeconds))
        Files.setLastModifiedTime(Files.createFile(dir.resolve(IconFiles.LOCK_FILE)), made)
        Files.setLastModifiedTime(dir, made)
        return dir
    }

    private val icon = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 5)

    @Test
    fun `a directory left by a process that is gone is removed, one whose process runs is not`() {
        // A process killed outright never runs its shutdown hooks.
        val holder = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"), "dev.hivens.libnotify.IconFilesHolderKt", runtimeDir.toString(),
        ).redirectErrorStream(true).start()
        try {
            val left = Path.of(URI.create(holder.inputStream.bufferedReader().readLine() ?: error("the holder printed nothing"))).parent
            // Past the grace a young directory gets, so only the lock decides.
            now = Instant.now().plusSeconds(120)

            inRuntimeDir().uriFor(icon)
            Files.exists(left) shouldBe true

            holder.destroyForcibly()
            holder.waitFor(10, TimeUnit.SECONDS) shouldBe true
            // Windows releases a dead process's locks a while after it ends,
            // when the system gets to it, so the next process may come too soon.
            val deadline = System.nanoTime() + 10_000_000_000L
            do {
                inRuntimeDir().uriFor(icon)
                if (!Files.exists(left)) break
                Thread.sleep(200)
            } while (System.nanoTime() < deadline)
            Files.exists(left) shouldBe false
        } finally {
            holder.destroyForcibly()
        }
    }

    @Test
    fun `a directory is only taken for abandoned once it is older than a moment`() {
        val starting = leftBehind("libnotify-icons-1-starting", ageSeconds = 0)
        val old = leftBehind("libnotify-icons-2-old", ageSeconds = 3_600)
        inRuntimeDir().uriFor(icon)
        Files.exists(starting) shouldBe true
        Files.exists(old) shouldBe false
    }

    @Test
    fun `this process's own directories are never taken for abandoned`() {
        // Testing their lock would close a channel to it and drop this process's lock.
        val own = leftBehind("libnotify-icons-${IconFiles.identity}-other", ageSeconds = 3_600)
        now = Instant.now().plusSeconds(120)
        inRuntimeDir().uriFor(icon)
        Files.exists(own) shouldBe true
    }

    @Test
    fun `another process with the same PID is not taken for this one`() {
        // Every instance of a Flatpak app runs as the same PID in a namespace of its own.
        val same = leftBehind("libnotify-icons-${ProcessHandle.current().pid()}-1-other", ageSeconds = 3_600)
        now = Instant.now().plusSeconds(120)
        inRuntimeDir().uriFor(icon)
        Files.exists(same) shouldBe false
    }

    @Test
    fun `the directory is locked even when the first icon comes from an interrupted thread`() {
        Thread.currentThread().interrupt()
        val dir = try {
            Path.of(URI.create(inRuntimeDir().uriFor(icon) ?: error("no file was written"))).parent
        } finally {
            Thread.interrupted()
        }
        // This process holds it, so a second lock from the same JVM overlaps.
        FileChannel.open(dir.resolve(IconFiles.LOCK_FILE), StandardOpenOption.WRITE).use { channel ->
            shouldThrow<OverlappingFileLockException> { channel.tryLock() }
        }
    }

    @Test
    fun `a file cleaned up behind its back is written again`() {
        val icons = inRuntimeDir()
        val file = Path.of(URI.create(icons.uriFor(icon) ?: error("no file was written")))
        Files.delete(file)
        icons.uriFor(icon) shouldBe file.toUri().toString()
        Files.exists(file) shouldBe true
    }

    @Test
    fun `a container without the host's runtime directory is recognised, one that shares it is not`() {
        val marker = Files.createFile(runtimeDir.resolve(".containerenv"))
        val log = LoggerFactory.getLogger("libnotify.test")
        IconFiles(log, listOf(marker)) { null }.containerWithoutRuntimeDir() shouldBe true
        IconFiles(log, listOf(marker)) { if (it == "XDG_RUNTIME_DIR") runtimeDir.toString() else null }
            .containerWithoutRuntimeDir() shouldBe false
        IconFiles(log, listOf(runtimeDir.resolve("absent"))) { null }.containerWithoutRuntimeDir() shouldBe false
    }
}
