package dev.hivens.libnotify.it.platform

import dev.hivens.libnotify.DismissReason
import dev.hivens.libnotify.Notification
import dev.hivens.libnotify.NotificationAction
import dev.hivens.libnotify.NotificationEvent
import dev.hivens.libnotify.Notifier
import dev.hivens.libnotify.NotifierConfig
import dev.hivens.libnotify.it.PlatformSmokeIT
import dev.hivens.libnotify.it.checkPng
import dev.hivens.libnotify.it.eventQueue
import dev.hivens.libnotify.it.expectEventually
import dev.hivens.libnotify.it.fail
import dev.hivens.libnotify.it.runCheck
import dev.hivens.libnotify.it.startWatchdog
import dev.hivens.libnotify.it.step

/**
 * The Windows or macOS backend driven as a plain program, so it runs as a
 * GraalVM native image as well as on the JVM. Nothing fakes the notification
 * service here, the same way [PlatformSmokeIT] does not: it posts real banners,
 * so run it on a CI runner rather than on a desktop somebody is using.
 *
 * Both platforms take the same steps because both go through the same public
 * API: create, post with an icon and actions, replace by tag, cancel, and the
 * Dismissed the library fires for that cancel itself. What this cannot show is
 * whether a banner was visible or what a click does, since nobody watches or
 * clicks on a runner. What it does show is that every foreign call and every
 * upcall target the backend needs is in the image.
 *
 * Exit code 0 means every step passed.
 */
fun main(): Unit = runCheck {
    startWatchdog()
    val events = eventQueue()

    val notifier = Notifier.create(
        NotifierConfig(
            appName = "libnotify native check",
            appId = "dev.hivens.libnotify.check",
        ),
    ) ?: fail("Notifier.create returned null on a runner where it has worked")
    notifier.onEvent { events.add(it) }
    step("created, capabilities: ${notifier.capabilities}")

    val notification = Notification(
        title = "libnotify native check",
        body = "a <b>body</b> & text",
        iconBytes = checkPng(64),
        actions = listOf(NotificationAction("one", "One"), NotificationAction("two", "Two")),
        tag = "native-check",
    )
    val handle = notifier.notify(notification) ?: fail("notify returned null")
    step("posted as ${handle.id}")

    val replaced = notifier.notify(notification.toBuilder().title("libnotify native check, replaced").build())
        ?: fail("the replacing notify returned null")
    if (replaced.id != handle.id) fail("the replace came back as ${replaced.id}, not ${handle.id}")
    step("replaced in place")

    val untagged = notifier.notify(Notification(title = "libnotify native check, to cancel"))
        ?: fail("the untagged notify returned null")
    if (!notifier.cancel(untagged)) fail("cancel returned false")
    // The library fires this one itself, so it is a contract even where the
    // runner shows nothing. The platform may report other dismissals around it,
    // the replaced toast for one, so look for it rather than take the first.
    expectEventually(events, NotificationEvent.Dismissed(untagged.id, DismissReason.CLOSED))
    step("cancelled")

    notifier.close()
    if (notifier.isOpen) fail("still open after close()")
    step("closed")
}
