package xyz.nekobyte.nekobox.ui

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.platform.app.InstrumentationRegistry

private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

/** Lets the screen come to rest, with [pause] ms for what neither idle check sees. */
fun ComposeTestRule.settle(pause: Long) {
    // The rule's clock drives Compose: the shell shows a screen once it has caught up.
    waitForIdle()
    instrumentation.waitForIdleSync()
    SystemClock.sleep(pause)
    instrumentation.waitForIdleSync()
}

/** Checks [condition] every [pause] ms; fails naming [what] after [timeout] ms. */
fun ComposeTestRule.await(what: String, timeout: Long = 20_000, pause: Long = 200, condition: () -> Boolean) {
    val deadline = SystemClock.elapsedRealtime() + timeout
    while (!condition()) {
        // The rule's clock drives Compose: what the shell shows comes as it catches up.
        waitForIdle()
        check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $what" }
        SystemClock.sleep(pause)
    }
}

/** The intent of the app's first activity [act] starts before [settle] returns, answered instead of started; null for none. */
fun intentStartedBy(settle: () -> Unit, act: () -> Unit): Intent? {
    var intent: Intent? = null
    val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(started: Intent): Instrumentation.ActivityResult? {
            if (started.component?.packageName != instrumentation.targetContext.packageName) return null
            if (intent == null) intent = started
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }
    instrumentation.addMonitor(monitor)
    try {
        act()
        settle()
    } finally {
        instrumentation.removeMonitor(monitor)
    }
    return intent
}

/** What [read] returns on the main thread, where views are read. */
fun <T> onMain(read: () -> T): T {
    var value: Result<T>? = null
    instrumentation.runOnMainSync { value = runCatching(read) }
    return value!!.getOrThrow()
}
