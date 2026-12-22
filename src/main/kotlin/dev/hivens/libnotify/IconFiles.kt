package dev.hivens.libnotify

import org.slf4j.Logger
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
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
 * stay in memory and never reach persistent storage. Elsewhere, and on a
 * session that failed to set it, the temporary directory stands in. Either way
 * the files live in a directory of this process's own, readable by nobody else
 * where the filesystem can say so.
 *
 * Files are named after the SHA-256 of their contents, so posting the same icon
 * again writes nothing, two notifications with the same icon share one file,
 * and no two different icons can ever collide on one name. A file is written
 * under another name and renamed into place, so the server never reads one half
 * written. They live until the process exits rather than until a notifier
 * closes, because a notification kept in a server's history, or in the Windows
 * Action Center, is drawn from that file again when the user opens it.
 *
 * A process that is killed, or crashes, never gets to delete them. So each
 * directory holds a lock on a file in it for as long as its process runs, and
 * the directories of others whose lock can be taken are removed, since the
 * system releases a lock when its owner dies. The process's [identity] in a
 * directory's name keeps this process away from its own directories: on
 * Linux, closing any channel to a lock file drops every lock the process holds
 * on it.
 */
internal class IconFiles(
    private val log: Logger,
    private val containerMarkers: List<Path> = CONTAINER_MARKERS,
    private val clock: () -> Instant = Instant::now,
    private val environment: (String) -> String? = System::getenv,
) {

    /** Content hash to the `file://` URI of the file holding those bytes. */
    private val written = ConcurrentHashMap<String, String>()

    @Volatile private var directory: Path? = null

    /** Until when no directory is tried again, after one could not be made. */
    @Volatile private var unusableUntil: Instant? = null

    /** Holds the lock on [directory]'s [LOCK_FILE] while this process runs. Never closed. */
    @Volatile private var lockChannel: FileChannel? = null

    /**
     * The `file://` URI of a file holding [bytes], or null when no directory
     * could be made, in which case the notification simply goes without an
     * image. Safe to call from any thread.
     */
    fun uriFor(bytes: ByteArray): String? {
        val digest = sha256(bytes)
        // Unless something like systemd-tmpfiles has cleaned it up since.
        written[digest]?.let { uri -> if (Files.exists(Path.of(URI.create(uri)))) return uri }
        val directory = directory() ?: return null
        val file = directory.resolve("icon-$digest${extensionOf(bytes)}")
        var partial: Path? = null
        return try {
            partial = Files.createTempFile(directory, ".icon-", ".partial")
            Files.write(partial, bytes)
            ignoringFailure { Files.setPosixFilePermissions(partial, PosixFilePermissions.fromString("rw-------")) }
            try {
                Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                // Windows refuses to replace a file the shell has open. The name
                // is the content hash, so the one there holds these bytes.
                if (!Files.exists(file)) throw e
                Files.deleteIfExists(partial)
            }
            file.toUri().toString().also { written[digest] = it }
        } catch (e: Exception) {
            partial?.let { ignoringFailure { Files.deleteIfExists(it) } }
            log.warn("could not write the icon file, posting without an image: {}", e.message)
            null
        }
    }

    @Synchronized
    private fun directory(): Path? {
        directory?.let { if (Files.isDirectory(it)) return it }
        unusableUntil?.let { if (clock() < it) return null }
        val parent = Path.of(runtimeDir() ?: System.getProperty("java.io.tmpdir"))
        return runCatching { createDirectory(parent) }
            .getOrElse {
                log.warn("could not make a directory for notification icons under {}: {}", parent, it.message)
                // Tried again later, as a full tmpfs empties again.
                unusableUntil = clock().plus(RETRY_DIRECTORY)
                null
            }
            ?.also {
                directory = it
                written.clear()
            }
    }

    /**
     * Whether this process runs in a container without the host's runtime
     * directory, where a notification server outside it gets paths to files
     * only the container sees.
     */
    internal fun containerWithoutRuntimeDir(): Boolean =
        environment("XDG_RUNTIME_DIR").isNullOrBlank() && containerMarkers.any { Files.exists(it) }

    /**
     * The session's runtime directory, or null to fall back to the temporary
     * one. Only Linux has the variable, and a session there is required to set
     * it, so saying it is missing is worth a line in the log: it means icons
     * reach the disk where they otherwise would not, and in a container that
     * the server cannot read them at all.
     */
    private fun runtimeDir(): String? {
        val value = environment("XDG_RUNTIME_DIR")
        if (!value.isNullOrBlank()) return value
        if (System.getProperty("os.name", "").lowercase().contains("linux")) {
            val tmp = System.getProperty("java.io.tmpdir")
            if (containerWithoutRuntimeDir()) {
                log.warn(
                    "XDG_RUNTIME_DIR is unset in this container, so notification icons are written under {}, " +
                        "where a notification server outside it cannot read them. Share the host's XDG_RUNTIME_DIR " +
                        "with the container and set the variable.",
                    tmp,
                )
            } else {
                log.info(
                    "XDG_RUNTIME_DIR is unset, so notification icons are written under {} instead of the session's " +
                        "tmpfs. They are deleted when this process exits.",
                    tmp,
                )
            }
        }
        return null
    }

    private fun createDirectory(parent: Path): Path {
        val prefix = "$PREFIX$identity-"
        // Windows has no POSIX permissions, and createTempDirectory refuses the
        // attribute there rather than ignoring it.
        val created = runCatching { Files.createTempDirectory(parent, prefix, ownerOnlyDirectory) }
            .getOrElse { Files.createTempDirectory(parent, prefix) }
        // One hook for the directory and whatever is in it at exit, where a
        // deleteOnExit per file would keep every icon's path until then. It
        // fails only when the JVM is already shutting down.
        ignoringFailure { Runtime.getRuntime().addShutdownHook(Thread({ deleteTree(created) }, "libnotify-icon-files")) }
        // Without the lock the icons still work. Where the filesystem refuses
        // locks, the others cannot take this one either and leave it alone.
        runCatching {
            val channel = FileChannel.open(created.resolve(LOCK_FILE), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            // tryLock, as lock() on a thread with its interrupt flag set
            // closes the channel and takes no lock. Nobody else knows this
            // file yet, so there is nothing to wait for.
            if (channel.tryLock() == null) {
                channel.close()
                error("the lock is held already")
            }
            lockChannel?.let { old -> ignoringFailure { old.close() } }
            lockChannel = channel
            removeAbandoned(parent)
        }.onFailure {
            log.warn(
                "could not lock {}: {}. Another process may take its icons for abandoned and remove them.",
                created, it.message,
            )
        }
        return created
    }

    /**
     * Delete the directories under [parent] whose process is gone. Best effort:
     * one that cannot be read or deleted is left as it is.
     */
    private fun removeAbandoned(parent: Path) {
        val ownPrefix = "$PREFIX$identity-"
        val candidates = runCatching {
            Files.newDirectoryStream(parent, "$PREFIX*").use { stream -> stream.toList() }
        }.getOrDefault(emptyList())
        for (dir in candidates) {
            // This process's own, from this copy of the class or another one.
            if (dir.fileName.toString().startsWith(ownPrefix)) continue
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue
            if (isAbandoned(dir)) {
                deleteTree(dir)
                log.debug("removed notification icons left by a process that is gone: {}", dir)
            }
        }
    }

    /**
     * Whether nobody holds the lock in [dir]. A directory younger than
     * [UNLOCKED_GRACE] never counts, as its process may have made the lock
     * file and not locked it yet.
     */
    private fun isAbandoned(dir: Path): Boolean {
        val lockFile = dir.resolve(LOCK_FILE)
        val made = runCatching { Files.getLastModifiedTime(dir, LinkOption.NOFOLLOW_LINKS).toInstant() }.getOrNull()
            ?: return false
        val lockMade = runCatching { Files.getLastModifiedTime(lockFile, LinkOption.NOFOLLOW_LINKS).toInstant() }.getOrNull()
        val newest = if (lockMade != null && lockMade > made) lockMade else made
        if (Duration.between(newest, clock()) < UNLOCKED_GRACE) return false
        if (lockMade == null) return true
        return runCatching {
            FileChannel.open(lockFile, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                lock?.release()
                lock != null
            }
        }.getOrDefault(false)
    }

    private fun deleteTree(dir: Path) {
        ignoringFailure {
            Files.newDirectoryStream(dir).use { stream -> stream.forEach { ignoringFailure { Files.delete(it) } } }
            Files.delete(dir)
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    internal companion object {
        private const val PREFIX = "libnotify-icons-"

        /**
         * What tells this process's directories from every other's: its PID
         * and when it started. The PID alone does not, as every instance of a
         * Flatpak app runs as the same small PID in a namespace of its own.
         */
        internal val identity: String = ProcessHandle.current().let { process ->
            val started = process.info().startInstant().map { it.toEpochMilli().toString() }.orElse("0")
            "${process.pid()}-$started"
        }

        /** How long to wait before trying again for a directory that could not be made. */
        private val RETRY_DIRECTORY: Duration = Duration.ofMinutes(1)

        /** What podman and docker put in every container they start. */
        private val CONTAINER_MARKERS = listOf(Path.of("/run/.containerenv"), Path.of("/.dockerenv"))

        /** The file whose lock tells that the process owning a directory still runs. */
        internal const val LOCK_FILE = ".lock"

        /** How old a directory has to be before another process may take it for abandoned. */
        private val UNLOCKED_GRACE: Duration = Duration.ofMinutes(1)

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
