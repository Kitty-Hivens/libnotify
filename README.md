<div align="center">
  <h1>libnotify</h1>
</div>

<div align="center">

[![License](https://img.shields.io/badge/license-Apache_2.0-86dbd7?style=for-the-badge&logoColor=D9E0EE&labelColor=1E202B)](LICENSE)
[![JDK](https://img.shields.io/badge/JDK-22+-BB86FC?style=for-the-badge&logo=openjdk&logoColor=D9E0EE&labelColor=1E202B)](#)
[![Platform](https://img.shields.io/badge/Linux%20%7C%20Windows%20%7C%20macOS-supported-86dbce?style=for-the-badge&logoColor=D9E0EE&labelColor=1E202B)](#)

</div>

<div align="center">
  <h3>Cross-platform desktop notifications for JVM 22+ via Project Panama.</h3>
</div>

---

System notifications -- the OS banner / notification-center kind, **not** a tray
icon. One small API over three native backends, reached through pure
`java.lang.foreign` (Project Panama) bindings: no JNI, no JNA, no GLib/GTK
pull-in on Linux, no WinRT projection on Windows, no Swift on macOS. Small enough
to read end-to-end in one sitting.

A sibling to [`libtray`](https://github.com/Kitty-Hivens/libtray): same binding
discipline, the opposite surface -- libtray owns a tray icon, libnotify posts
notifications. Use both, or either.

<details>
  <summary>Platform backends</summary>

| Platform | Backend                                                | Notes                                                                                                                                                                                                                                                                                |
|----------|--------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Linux    | `org.freedesktop.Notifications` over D-Bus             | Talks to the desktop's notification daemon directly via libdbus (Dunst, Mako, Fnott, Plasma, GNOME Shell, Xfce, Quickshell). No GLib / libnotify-C runtime dependency. Full surface: actions, urgency, images, replace-in-place, and `ActionInvoked` / `NotificationClosed` signals. |
| Windows  | `Windows.UI.Notifications.ToastNotification` (WinRT)   | The real system toast, driven through raw WinRT activation in `combase.dll`. **Requires a registered AUMID** (an installed Start-menu shortcut, or COM server, carrying the app id) -- the shell silently drops toasts under an unregistered id.                                     |
| macOS    | `NSUserNotificationCenter` via the Objective-C runtime | Works from a plain `java ...` process -- no signed `.app` bundle, no entitlements. Deprecated by Apple since macOS 11 but still functional; the modern `UNUserNotificationCenter` path (which needs a bundle) is detected and planned.                                               |

Each backend lives in its own package so consumers can audit / patch the one
that affects them without grokking the others.
</details>

<details>
  <summary>Install</summary>

```kotlin
dependencies {
    implementation("dev.hivens:libnotify:0.4.0")
}
```

**NixOS.** On Linux libnotify loads libdbus through
[solibfinder](https://github.com/Kitty-Hivens/solibfinder), which also finds
it where the dynamic linker does not by name: on NixOS, or under a JDK from
nixpkgs, it takes the copy the desktop already has open. When that finds
nothing, the log says so. Then pass the path,
`-Ddev.hivens.libdbus=/nix/store/...-dbus-<version>-lib/lib/libdbus-1.so.3`,
or the directory in `java.library.path`. On the module path, grant native
access to `solibfinder` too, the automatic module name of its jar.

Requires JDK 22+ (Project Panama). Caller must pass
`--enable-native-access=ALL-UNNAMED` (or grant the library's module
specifically) to permit the native calls.
</details>

<details>
  <summary>GraalVM native image</summary>

The jar ships its reachability metadata in
`META-INF/native-image/dev.hivens/libnotify/`, which `native-image` picks up by
itself: no flags, no hand-written configuration. Pass
`--enable-native-access=ALL-UNNAMED` to `native-image` as well. The library
decodes no images, so an image that uses it stays a single executable: no
`java.desktop`, and none of the JDK libraries that otherwise sit beside the
binary.

On macOS a native image has to live in an `.app` bundle carrying a
`CFBundleIdentifier`. `NSUserNotificationCenter` hands no notification center to
a process without one, so `Notifier.create` returns null for a bare executable,
the same graceful degradation as a machine with no notification service. Running
on the JVM never shows this, since the JDK is itself a bundle.

CI builds a check program as a native image against the jar and its metadata and
runs it on Linux, Windows and macOS on every change, using GraalVM for JDK 25.
The metadata itself is generated from the code and compared with the committed
file on every build, so a binding change cannot quietly leave a native consumer
behind.
</details>

<details>
  <summary>Use</summary>

```kotlin
import dev.hivens.libnotify.*

val notifier = Notifier.create(
    NotifierConfig(
        appName = "MyApp",
        appId = "com.example.MyApp",             // Windows AUMID and Linux desktop-entry
        defaultIconBytes = Files.readAllBytes(Path.of("icon.png")),
    ),
) ?: return  // notifications not available here -- degrade gracefully

val subscription = notifier.onEvent { event ->
    when (event) {
        is NotificationEvent.Activated     -> focusMainWindow()
        is NotificationEvent.ActionInvoked -> when (event.actionId) {
            "open"   -> openDownload(event.notificationId)
            "folder" -> showInFolder(event.notificationId)
        }
        // Later versions may add event types: let them pass.
        else -> Unit
    }
}

val handle = notifier.notify(
    Notification(
        title = "Download finished",
        body = "myapp-1.4.0.zip is ready.",
        urgency = Urgency.NORMAL,
        actions = listOf(
            NotificationAction(id = "open", label = "Open"),
            NotificationAction(id = "folder", label = "Show in folder"),
        ),
        tag = "download-myapp-140",   // posting again with this tag replaces the banner in place
    ),
)

// later, to take it down yourself:
handle?.let { notifier.cancel(it) }

// on shutdown
subscription.close()
notifier.close()
```

The same from Java:

```java
NotifierConfig config = new NotifierConfig.Builder("MyApp").appId("com.example.MyApp").build();
Notifier notifier = Notifier.create(config);
if (notifier == null) return;  // notifications not available here

// Keep both open for as long as the app wants clicks: a closed subscription
// or notifier hears nothing.
Subscription events = notifier.onEvent(event -> {
    if (event instanceof NotificationEvent.ActionInvoked invoked) openDownload(invoked.getActionId());
});
notifier.notify(new Notification.Builder("Download finished")
        .body("myapp-1.4.0.zip is ready.")
        .actions(List.of(new NotificationAction("open", "Open")))
        .tag("download-myapp-140")
        .build());

// on shutdown
events.close();
notifier.close();
```

`appId` doubles as the Windows AUMID and the Linux `desktop-entry` hint, which
notification servers group by. A reverse-DNS id that matches your `.desktop`
file name serves both.

Read [`NotifierCapabilities`](src/main/kotlin/dev/hivens/libnotify/NotifierCapabilities.kt)
(`notifier.capabilities`) to adapt before posting -- on Linux it reflects the
running daemon's `GetCapabilities`, on Windows and macOS it is fixed. A backend
silently drops what it cannot do (an extra action, an image) rather than failing
the post.
</details>

<details>
  <summary>Behaviour contract</summary>

- **Degrade, don't throw.** `Notifier.create` returns null when no backend is
  available; `notify` returns null and `cancel` returns false on failure.
  Notifications are non-essential UX -- a daemon restart or an unregistered
  AUMID becomes "no banner", never a crashed host.
- **`notify` blocks.** It waits for the notification service to answer, up to
  several seconds if the service hangs, so call it off your UI thread. A handle
  means the service accepted the post, not that anyone saw it: do-not-disturb
  accepts and shows nothing.
- **Events arrive in order, on one thread.** Each notifier delivers all its events
  on a thread of its own, one at a time, on every platform. A listener needs no
  locking for its own state, but should stay short. Hop to your UI thread
  yourself before touching UI state.
- **`cancel` reports back before it returns.** A successful `cancel` delivers
  exactly one `Dismissed` with reason `CLOSED` before returning, so it never
  lands after a new post that reuses the tag. Called from a listener, it is
  delivered right after the current event instead, since a listener is never
  entered twice at once.
- **Replace by tag.** A [`Notification.tag`] reused while the prior banner is
  live replaces it in place where the platform supports it.
- **`Activated` vs `ActionInvoked`.** A click on the body is `Activated`; a
  click on a button is `ActionInvoked` with that action's id.
</details>

<details>
  <summary>Status</summary>

**Pre-1.0.** API may still shift before 1.0.

- **Linux** -- verified end-to-end against a live daemon (post, replace, cancel,
  capabilities, and the `NotificationClosed` signal round-trip). The primary
  downstream is the Nexira launcher on Hyprland.
- **Windows** -- toast show / replace / cancel and the activation-callback path
  are implemented to the WinRT ABI; on-metal verification on Win10/Win11 is
  pending (the libtray model: foundation first, tester-verified after).
- **macOS** -- the `NSUserNotification` backend is implemented (post, replace,
  cancel, icon, actions, activation delegate); on-device verification is
  pending. The modern `UNUserNotificationCenter` backend is planned for bundled,
  signed apps.
</details>

---

> Apache License 2.0 -- fork it, ship it, sell it. Patches welcome but not required.
