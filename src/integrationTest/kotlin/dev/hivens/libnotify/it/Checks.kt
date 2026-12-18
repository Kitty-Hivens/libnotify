package dev.hivens.libnotify.it

import dev.hivens.libnotify.NotificationEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.Deflater
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/**
 * What the native-image check programs are built from. They are plain programs
 * rather than tests because a GraalVM native image is built from one main class
 * and must not carry a test framework: the frameworks' jars bring native-image
 * metadata of their own, which would hide a gap in the library's. So no JUnit
 * and no assertion library here, just these helpers and an exit code.
 *
 * The same code also runs on the JVM, under the tracing agent, which is how the
 * JDK entries in the shipped metadata are recorded (`./gradlew nativeAgentRun`).
 */

/**
 * Stop with a failure message. An AssertionError, like the assertion library's
 * `fail`, so the fake daemon can report a broken contract the same way whether
 * it runs under a test or inside a check program, where [runCheck] turns it
 * into a non-zero exit code.
 */
internal fun fail(message: String): Nothing = throw AssertionError(message)

/**
 * Run a check program's body: exit code 0 when every step passed, 1 with the
 * reason on the first failure. Nothing is thrown out of main, since a stack
 * trace from a native image says little.
 */
internal fun runCheck(body: () -> Unit) {
    try {
        body()
    } catch (t: Throwable) {
        System.err.println("FAIL: ${t.message ?: t.toString()}")
        t.printStackTrace()
        exitProcess(1)
    }
    step("PASS")
    exitProcess(0)
}

/** Report a step that passed, so a CI log says how far the check got. */
internal fun step(message: String) {
    println("ok: $message")
}

/**
 * Kill the process if the check has not finished in [seconds]. A native image
 * that hangs on a native call would otherwise sit there until the CI job's own
 * timeout, with no output saying where it stopped.
 */
internal fun startWatchdog(seconds: Long = 120) {
    val thread = Thread({
        Thread.sleep(seconds * 1_000)
        System.err.println("FAIL: the check did not finish within $seconds s")
        Runtime.getRuntime().halt(1)
    }, "native-check-watchdog")
    thread.isDaemon = true
    thread.start()
}

/** Wait for [expected], failing on the first event that is not it. */
internal fun expect(events: BlockingQueue<NotificationEvent>, expected: NotificationEvent) {
    val event = events.poll(10, TimeUnit.SECONDS) ?: fail("no event within 10 s, expected $expected")
    if (event != expected) fail("got $event, expected $expected")
    step("event $event")
}

/**
 * Wait for [expected], passing over any other event. For the platforms that
 * report dismissals of their own around a replaced or cancelled notification.
 */
internal fun expectEventually(events: BlockingQueue<NotificationEvent>, expected: NotificationEvent) {
    val seen = ArrayList<NotificationEvent>()
    val deadline = System.nanoTime() + 10_000_000_000L
    while (System.nanoTime() < deadline) {
        val event = events.poll(200, TimeUnit.MILLISECONDS) ?: continue
        if (event == expected) {
            step("event $event, after $seen")
            return
        }
        seen.add(event)
    }
    fail("no $expected within 10 s, saw $seen")
}

internal fun eventQueue(): BlockingQueue<NotificationEvent> = LinkedBlockingQueue()

/**
 * PNG bytes of a [side] by [side] image, two colours so a flipped decode shows.
 *
 * Written byte by byte rather than through ImageIO, which would be the obvious
 * way: encoding one pulls AWT into the image, and AWT's JNI initialisation is
 * platform-specific metadata that has nothing to do with the library. Windows
 * passes icon bytes to the shell as a file and macOS decodes them through
 * AppKit, so a check on either must not need AWT to produce a fixture.
 */
internal fun checkPng(side: Int): ByteArray {
    val stride = side * 4
    val raw = ByteArray(side * (stride + 1))
    for (y in 0 until side) {
        val row = y * (stride + 1)
        raw[row] = 0  // filter type: none
        for (x in 0 until side) {
            val pixel = if (x < side / 2) OPAQUE_PURPLE else OPAQUE_BLACK
            val at = row + 1 + x * 4
            raw[at] = (pixel ushr 16).toByte()      // R
            raw[at + 1] = (pixel ushr 8).toByte()   // G
            raw[at + 2] = pixel.toByte()            // B
            raw[at + 3] = (pixel ushr 24).toByte()  // A
        }
    }
    val header = ByteBuffer.allocate(13)
        .putInt(side)
        .putInt(side)
        .put(8)   // bit depth
        .put(6)   // colour type: RGBA
        .put(0)   // deflate
        .put(0)   // adaptive filtering
        .put(0)   // no interlace
        .array()
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
    writeChunk(out, "IHDR", header)
    writeChunk(out, "IDAT", deflate(raw))
    writeChunk(out, "IEND", ByteArray(0))
    return out.toByteArray()
}

/**
 * JPEG bytes of a [side] by [side] image, encoded through ImageIO. Only the
 * Linux check posts one: a consumer's icon is whatever ImageIO reads, and each
 * reader brings JDK metadata of its own into a native image, so the backend
 * that decodes icons is checked against more than one.
 */
internal fun checkJpeg(side: Int): ByteArray {
    val image = BufferedImage(side, side, BufferedImage.TYPE_INT_RGB)
    for (y in 0 until side) {
        for (x in 0 until side) {
            image.setRGB(x, y, if (x < side / 2) OPAQUE_PURPLE else OPAQUE_BLACK)
        }
    }
    val out = ByteArrayOutputStream()
    if (!ImageIO.write(image, "JPEG", out)) fail("no ImageIO writer for JPEG")
    return out.toByteArray()
}

/** One PNG chunk: length, type, data, and the CRC over the type and the data. */
private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
    val typeBytes = type.toByteArray(Charsets.US_ASCII)
    out.write(ByteBuffer.allocate(4).putInt(data.size).array())
    out.write(typeBytes)
    out.write(data)
    val crc = CRC32()
    crc.update(typeBytes)
    crc.update(data)
    out.write(ByteBuffer.allocate(4).putInt(crc.value.toInt()).array())
}

private fun deflate(raw: ByteArray): ByteArray {
    val deflater = Deflater()
    try {
        deflater.setInput(raw)
        deflater.finish()
        val out = ByteArrayOutputStream(raw.size / 2)
        val buffer = ByteArray(8192)
        while (!deflater.finished()) {
            out.write(buffer, 0, deflater.deflate(buffer))
        }
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}

private const val OPAQUE_PURPLE = 0xFFBB86FC.toInt()
private const val OPAQUE_BLACK = 0xFF000000.toInt()
