package xyz.nekobyte.nekobox.ui

import xyz.nekobyte.nekobox.ui.compose.GlassFrost
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Counts the recordings of the window's glass, in all and by the screen that made them, while open. */
class GlassRecordings : AutoCloseable {
    private val bySource = ConcurrentHashMap<Any, AtomicLong>()
    private val all = AtomicLong()

    init {
        GlassFrost.onRecord = { source ->
            all.incrementAndGet()
            if (source != null) bySource.getOrPut(source) { AtomicLong() }.incrementAndGet()
        }
    }

    val total get() = all.get()

    operator fun get(source: Any) = bySource[source]?.get() ?: 0L

    override fun close() {
        GlassFrost.onRecord = null
    }
}
