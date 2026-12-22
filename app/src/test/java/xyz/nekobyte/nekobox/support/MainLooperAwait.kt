package xyz.nekobyte.nekobox.support

import android.os.Looper
import org.robolectric.Shadows.shadowOf

/** Runs the main looper every [pause] ms until [condition] holds; fails naming [what] after [timeout] ms. */
fun await(what: String, timeout: Long = 10_000, pause: Long = 10, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeout
    while (true) {
        shadowOf(Looper.getMainLooper()).idle()
        if (condition()) return
        check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
        Thread.sleep(pause)
    }
}
