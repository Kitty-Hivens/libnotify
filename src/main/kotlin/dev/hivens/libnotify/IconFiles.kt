package dev.hivens.libnotify

import org.slf4j.Logger
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Hands icon bytes to the platform as a file, which is how two of the three
 * backends take an image: a freedesktop server reads the path in the
 * `image-path` hint, and the Windows shell reads the `src` of a toast's image
 * element. Neither takes bytes inline, and this library decodes nothing, so
 * whatever the desktop can display goes through untouched.
 *
 * Where the file goes matters, since an icon can be a photograph or somebody's
 * avatar. On Linux `XDG_RUNTIME_DIR` is a tmpfs the session owns, so the bytes
 * stay in memory and never reach persistent storage; elsewhere, and on a
 * session that failed to set it, the temporary directory stands in. Either way
 * the files live in a directory of this process's own, readable by nobody else
 * where the filesystem can say so.
 *
 * Files are named after the SHA-256 of their contents, so posting the same icon
 * again writes nothing, two notifications with the same icon share one file,
 * and no two different icons can ever collide on one name. They live until the
 * process exits rather than until a notifier closes, because a notification
 * kept in a server's history, or in the Windows Action Center, is drawn from
 * that file again when the user opens it.
 */
internal class IconFiles(private val log: Logger) {

    /** Content hash to the `file://` URI of the file holding those bytes. */
    private val written = ConcurrentHashMap<String, String>()

    @Volatile private var directory: Path? = null
    @Volatile private var unusable = false

    /**
     * The `file://` URI of a file holding [bytes], or null when no directory
     * could be made, in which case the notification simply goes without an
     * image. Safe to call from any thread.
     */
    fun uriFor(bytes: ByteArray): String? {
        val digest = sha256(bytes)
        written[digest]?.let { return it }
        val directory = directory() ?: return null
        return runCatching {
            val file = directory.resolve("icon-$digest${extensionOf(bytes)}")
            try {
                Files.write(file, bytes, StandardOpenOption.CREATE_NEW)
                runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
                file.toFile().deleteOnExit()
            } catch (_: FileAlreadyExistsException) {
                // Another thread wrote this icon already, and the name is its content hash.
            }
            file.toUri().toString().also { written[digest] = it }
        }.getOrElse {
            log.warn("could not write the icon file, posting without an image: {}", it.message)
            null
        }
    }

    @Synchronized
    private fun directory(): Path? {
        directory?.let { return it }
        if (unusable) return null
        val parent = Path.of(runtimeDir() ?: System.getProperty("java.io.tmpdir"))
        return runCatching { createDirectory(parent) }
            .getOrElse {
                log.warn("could not make a directory for notification icons under {}: {}", parent, it.message)
                unusable = true
                null
            }
            ?.also { directory = it }
    }

    /**
     * The session's runtime directory, or null to fall back to the temporary
     * one. Only Linux has the variable, and a session there is required to set
     * it, so saying it is missing is worth a line in the log: it means icons
     * reach the disk where they otherwise would not.
     */
    private fun runtimeDir(): String? {
        val value = System.getenv("XDG_RUNTIME_DIR")
        if (!value.isNullOrBlank()) return value
        if (System.getProperty("os.name", "").lowercase().contains("linux")) {
            log.info(
                "XDG_RUNTIME_DIR is unset, so notification icons are written under {} instead of the session's " +
                    "tmpfs. They are deleted when this process exits.",
                System.getProperty("java.io.tmpdir"),
            )
        }
        return null
    }

    private fun createDirectory(parent: Path): Path {
        // Windows has no POSIX permissions, and createTempDirectory refuses the
        // attribute there rather than ignoring it.
        val created = runCatching { Files.createTempDirectory(parent, PREFIX, ownerOnlyDirectory) }
            .getOrElse { Files.createTempDirectory(parent, PREFIX) }
        created.toFile().deleteOnExit()
        return created
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        private const val PREFIX = "libnotify-icons-"

        private val ownerOnlyDirectory =
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

        /**
         * The file extension for what [bytes] look like. Reading the first few
         * bytes is not decoding: it is there because a server may pick its
         * loader by extension, and this library no longer knows what the
         * consumer handed it. An unrecognised shape gets no extension, which
         * leaves the server to sniff the contents as it would anyway.
         */
        fun extensionOf(bytes: ByteArray): String = when {
            bytes.startsWith(0x89, 'P'.code, 'N'.code, 'G'.code) -> ".png"
            bytes.startsWith(0xFF, 0xD8, 0xFF) -> ".jpg"
            bytes.startsWith('G'.code, 'I'.code, 'F'.code, '8'.code) -> ".gif"
            bytes.startsWith('B'.code, 'M'.code) -> ".bmp"
            bytes.startsWith('R'.code, 'I'.code, 'F'.code, 'F'.code) -> ".webp"
            bytes.startsWith(0x00, 0x00, 0x01, 0x00) -> ".ico"
            looksLikeSvg(bytes) -> ".svg"
            else -> ""
        }

        private fun ByteArray.startsWith(vararg prefix: Int): Boolean =
            size >= prefix.size && prefix.withIndex().all { (i, b) -> this[i] == b.toByte() }

        /** An XML declaration or an `<svg` element inside the first line or two. */
        private fun looksLikeSvg(bytes: ByteArray): Boolean {
            val head = String(bytes, 0, minOf(bytes.size, 256), Charsets.US_ASCII)
            return head.startsWith("<?xml") || head.trimStart().startsWith("<svg")
        }
    }
}
