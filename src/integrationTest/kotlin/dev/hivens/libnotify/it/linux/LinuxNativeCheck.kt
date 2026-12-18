package dev.hivens.libnotify.it.linux

import dev.hivens.libnotify.DismissReason
import dev.hivens.libnotify.Notification
import dev.hivens.libnotify.NotificationAction
import dev.hivens.libnotify.NotificationEvent
import dev.hivens.libnotify.Notifier
import dev.hivens.libnotify.NotifierConfig
import dev.hivens.libnotify.it.FakeDaemon
import dev.hivens.libnotify.it.checkPng
import dev.hivens.libnotify.it.eventQueue
import dev.hivens.libnotify.it.expect
import dev.hivens.libnotify.it.fail
import dev.hivens.libnotify.it.runCheck
import dev.hivens.libnotify.it.startWatchdog
import dev.hivens.libnotify.it.step
import java.nio.file.Files
import java.nio.file.Path

/**
 * The freedesktop backend driven end to end as a plain program, so it runs as a
 * GraalVM native image as well as on the JVM. It needs a session bus nobody else
 * uses, which the `nativeCheck` and `nativeAgentRun` tasks provide, and it plays
 * the notification server itself with the same [FakeDaemon] the integration
 * tests use.
 *
 * Covers what a native image is most likely to break: loading libdbus and
 * binding every downcall, the capability handshake, handing an icon to the
 * server as a file, a post with actions and hints, a replace by tag, a cancel,
 * and the two incoming signals read back off the connection. Exit code 0 means
 * every step passed.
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

    // The icon reached the server as a file in the session's runtime directory,
    // holding the bytes untouched: this backend decodes nothing.
    val file = posted.imageFile ?: fail("the icon did not reach the server as an image-path hint")
    if (!file.startsWith(Path.of(System.getenv("XDG_RUNTIME_DIR")))) fail("the icon file landed at $file")
    if (!Files.readAllBytes(file).contentEquals(icon)) fail("the icon file does not hold the bytes we posted")
    if (posted.legacyImagePath != posted.imagePath) fail("the two spellings of the hint disagree")
    step("the icon reached the server as $file")

    // Not an image at all: the library has no opinion, the server decides.
    if (notifier.notify(notification.toBuilder().iconBytes(byteArrayOf(1, 2, 3)).build()) == null) {
        fail("a notify with bytes that are no image returned null")
    }
    val oddBytes = daemon.awaitNotify().imageFile ?: fail("bytes that are no image did not reach the server")
    if (Files.readAllBytes(oddBytes).size != 3) fail("the file does not hold the three bytes posted")
    step("bytes that are no image went out untouched")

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
