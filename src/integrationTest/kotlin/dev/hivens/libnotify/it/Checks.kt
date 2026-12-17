package dev.hivens.libnotify.it

import dev.hivens.libnotify.NotificationEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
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

/** PNG bytes of a [side] by [side] image, two colours so a flipped decode shows. */
internal fun checkPng(side: Int): ByteArray = encoded(side, "PNG", BufferedImage.TYPE_INT_ARGB)

/**
 * JPEG bytes of a [side] by [side] image. A second encoding on purpose: a
 * consumer's icon is whatever ImageIO reads, and each reader brings JDK
 * metadata of its own into a native image.
 */
internal fun checkJpeg(side: Int): ByteArray = encoded(side, "JPEG", BufferedImage.TYPE_INT_RGB)

private fun encoded(side: Int, format: String, imageType: Int): ByteArray {
    val image = BufferedImage(side, side, imageType)
    for (y in 0 until side) {
        for (x in 0 until side) {
            image.setRGB(x, y, if (x < side / 2) OPAQUE_PURPLE else OPAQUE_BLACK)
        }
    }
    val out = ByteArrayOutputStream()
    if (!ImageIO.write(image, format, out)) fail("no ImageIO writer for $format")
    return out.toByteArray()
}

private const val OPAQUE_PURPLE = 0xFFBB86FC.toInt()
private const val OPAQUE_BLACK = 0xFF000000.toInt()
