package xyz.nekobyte.nekobox.support

import org.junit.rules.ExternalResource
import xyz.nekobyte.nekobox.ktx.Logs

/** Drops log lines while a test runs: the default sink writes through the native core, which JVM tests do not load. */
class MuteLogs : ExternalResource() {
    private val sink = Logs.sink

    override fun before() {
        Logs.sink = {}
    }

    override fun after() {
        Logs.sink = sink
    }
}
