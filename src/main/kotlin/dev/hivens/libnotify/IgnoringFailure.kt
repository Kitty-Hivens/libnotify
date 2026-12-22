package dev.hivens.libnotify

/**
 * Run [body] and drop whatever it throws.
 *
 * For cleanup and best-effort calls, where a failure has nothing left to
 * change. `runCatching` with its result thrown away reads the same, and Kotlin
 * 2.5 flags that as a possibly forgotten answer, so this says the intent and
 * leaves the warning free to catch a result that really was forgotten. A path
 * that wants to know uses `runCatching` and reads what it got.
 */
internal inline fun ignoringFailure(body: () -> Unit) {
    try {
        body()
    } catch (_: Throwable) {
        // The point of the function.
    }
}
