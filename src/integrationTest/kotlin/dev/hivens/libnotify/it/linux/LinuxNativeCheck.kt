package dev.hivens.libnotify.it.linux

import dev.hivens.libnotify.DismissReason
import dev.hivens.libnotify.Notification
import dev.hivens.libnotify.NotificationAction
import dev.hivens.libnotify.NotificationEvent
import dev.hivens.libnotify.Notifier
import dev.hivens.libnotify.NotifierConfig
import dev.hivens.libnotify.it.FakeDaemon
import dev.hivens.libnotify.it.checkJpeg
import dev.hivens.libnotify.it.checkPng
import dev.hivens.libnotify.it.eventQueue
import dev.hivens.libnotify.it.expect
import dev.hivens.libnotify.it.fail
import dev.hivens.libnotify.it.runCheck
import dev.hivens.libnotify.it.startWatchdog
import dev.hivens.libnotify.it.step

/**
 * The freedesktop backend driven end to end as a plain program, so it runs as a
 * GraalVM native image as well as on the JVM. It needs a session bus nobody else
 * uses, which the `nativeCheck` and `nativeAgentRun` tasks provide, and it plays
 * the notification server itself with the same [FakeDaemon] the integration
 * tests use.
 *
 * Covers what a native image is most likely to break: loading libdbus and
 * binding every downcall, the capability handshake, decoding an icon through
 * AWT and ImageIO into the `image-data` hint, a post with actions and hints, a
 * replace by tag, a cancel, and the two incoming signals read back off the
 * connection. Exit code 0 means every step passed.
 */
fun main(): Unit = runCheck {
    startWatchdog()
    val daemon = FakeDaemon()
    val events = eventQueue()

    val notifier = Notifier.create(
        NotifierConfig(
            appName = "libnotify native check",
            appId = "dev.hivens.libnotify.check",
        ),
    ) ?: fail("Notifier.create returned null on a bus with a server on it")
    notifier.onEvent { events.add(it) }
    if (!notifier.capabilities.actions) fail("the server advertised actions and capabilities says otherwise")
    step("created, server capabilities read: ${notifier.capabilities}")

    val icon = checkPng(64)
    val notification = Notification(
        title = "libnotify native check",
        body = "a <b>body</b> & text",
        iconBytes = icon,
        actions = listOf(NotificationAction("one", "One"), NotificationAction("two", "Two")),
        category = "im.received",
        tag = "native-check",
    )
    val handle = notifier.notify(notification) ?: fail("notify returned null")
    val posted = daemon.awaitNotify()
    step("posted as server id ${posted.id}")

    // The body goes out escaped, since the fake advertises body-markup.
    if (posted.body != "a &lt;b&gt;body&lt;/b&gt; &amp; text") fail("body reached the server as '${posted.body}'")
    if (posted.actions != listOf("default", "", "one", "One", "two", "Two")) fail("actions: ${posted.actions}")
    if (posted.hints["desktop-entry"] != "dev.hivens.libnotify.check") fail("hints: ${posted.hints.keys}")

    // The icon was decoded through AWT and ImageIO inside the image: the one
    // part of this backend that needs JDK metadata of its own.
    val image = posted.image ?: fail("the icon did not reach the server as an image-data hint")
    if (image.width != 64 || image.height != 64) fail("image-data is ${image.width}x${image.height}, expected 64x64")
    if (image.rowstride != 64 * 4 || !image.hasAlpha || image.channels != 4 || image.bitsPerSample != 8) {
        fail("image-data layout: rowstride ${image.rowstride}, alpha ${image.hasAlpha}, ${image.channels} channels")
    }
    if (image.pixels.size != 64 * 64 * 4) fail("image-data carries ${image.pixels.size} bytes")
    // Top-left purple, top-right black, red byte first.
    val left = image.pixels.copyOfRange(0, 4).map { it.toInt() and 0xFF }
    val right = image.pixels.copyOfRange(63 * 4, 64 * 4).map { it.toInt() and 0xFF }
    if (left != listOf(0xBB, 0x86, 0xFC, 0xFF)) fail("the first pixel reached the server as $left")
    if (right != listOf(0x00, 0x00, 0x00, 0xFF)) fail("the last pixel of the first row reached the server as $right")
    step("the icon decoded and marshalled as it does on the JVM")

    // Past the 256 px ceiling: decoded, scaled through Graphics2D and sent at
    // 256. The scaling path pulls JDK entries of its own into a native image.
    if (notifier.notify(notification.toBuilder().iconBytes(checkPng(300)).build()) == null) {
        fail("the oversized-icon notify returned null")
    }
    val scaled = daemon.awaitNotify().image ?: fail("the oversized icon did not reach the server")
    if (scaled.width != 256 || scaled.height != 256) fail("an oversized icon arrived as ${scaled.width}x${scaled.height}")
    step("an oversized icon was scaled to 256x256")

    // Another reader: whatever a consumer passes is read by ImageIO, and each
    // reader has JDK metadata of its own.
    if (notifier.notify(notification.toBuilder().iconBytes(checkJpeg(48)).build()) == null) {
        fail("the JPEG-icon notify returned null")
    }
    val jpeg = daemon.awaitNotify().image ?: fail("the JPEG icon did not reach the server")
    if (jpeg.width != 48 || jpeg.height != 48) fail("a JPEG icon arrived as ${jpeg.width}x${jpeg.height}")
    step("a JPEG icon decoded")

    // Same tag: the server is asked to replace the banner in place.
    val replaced = notifier.notify(notification.toBuilder().title("libnotify native check, replaced").build())
        ?: fail("the replacing notify returned null")
    val second = daemon.awaitNotify()
    if (second.replacesId != posted.id) fail("the replace carried replaces_id ${second.replacesId}")
    if (second.id != posted.id) fail("the server issued ${second.id} for a replace of ${posted.id}")
    if (replaced.id != handle.id) fail("the replace came back as ${replaced.id}, not ${handle.id}")
    step("replaced in place")

    // A click on the body, then on an action the post offered.
    daemon.click(posted.id)
    expect(events, NotificationEvent.Activated(handle.id))
    daemon.click(posted.id, "two")
    expect(events, NotificationEvent.ActionInvoked(handle.id, "two"))

    // The server closing one of its own.
    daemon.closed(posted.id, EXPIRED_REASON)
    expect(events, NotificationEvent.Dismissed(handle.id, DismissReason.EXPIRED))

    // An untagged post, cancelled through the API.
    val untagged = notifier.notify(Notification(title = "libnotify native check, to cancel"))
        ?: fail("the untagged notify returned null")
    val cancelable = daemon.awaitNotify()
    if (!notifier.cancel(untagged)) fail("cancel returned false")
    if (daemon.awaitCloseRequest() != cancelable.id) fail("CloseNotification carried the wrong id")
    expect(events, NotificationEvent.Dismissed(untagged.id, DismissReason.CLOSED))
    step("cancelled")

    notifier.close()
    if (notifier.isOpen) fail("still open after close()")
    daemon.close()
    step("closed")
}

/** freedesktop NotificationClosed reason 1: the notification expired. */
private const val EXPIRED_REASON = 1
