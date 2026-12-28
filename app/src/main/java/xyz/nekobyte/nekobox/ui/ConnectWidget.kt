package xyz.nekobyte.nekobox.ui

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.text.format.Formatter
import android.util.SizeF
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.VisibleForTesting
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.Action
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.SpeedDisplayData
import xyz.nekobyte.nekobox.aidl.TrafficData
import xyz.nekobyte.nekobox.bg.BaseService
import xyz.nekobyte.nekobox.bg.NekoBoxConnection
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.dns.DnsMode
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.getColorAttr
import xyz.nekobyte.nekobox.utils.Theme
import xyz.nekobyte.nekobox.widget.OrbRing
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The home-screen widget: the connect button's orb, the profile, its group, the state, live speed and quick-switch chips. */
class ConnectWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ConnectWidgets.ACTION_REFRESH) ConnectWidgets.refresh(context, goAsync()) else super.onReceive(context, intent)
    }

    // AppWidgetProvider calls onUpdate immediately after onRestored, in the same broadcast.
    private var restoredFrom: IntArray? = null

    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        val manager = AppWidgetManager.getInstance(context)
        for (id in newWidgetIds) WidgetStyles.markRestored(manager, id, false)
        restoredFrom = oldWidgetIds
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        ConnectWidgets.refresh(context, goAsync(), restoredFrom, appWidgetIds)
        restoredFrom = null
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        ConnectWidgets.refresh(context, goAsync(), appWidgetIds)
    }

    // A new size can take another layout.
    override fun onAppWidgetOptionsChanged(context: Context, appWidgetManager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle) {
        ConnectWidgets.refresh(context, goAsync())
    }

    // The last widget removed: a drawing that finds none lets go of the watch and the check.
    override fun onDisabled(context: Context) {
        ConnectWidgets.refresh(context, goAsync())
    }
}

/** Draws the widgets again while they show the service running, in case its process ended unseen. */
class ConnectWidgetCheck(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        ConnectWidgets.redraw(applicationContext)
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logs.w("widget redraw", e)
        Result.retry()
    }
}

/**
 * Draws the connect widgets in the app's process, which holds the settings and the selection; the service's process
 * asks for a new drawing when the connection changes and posts the live speed itself. Nothing runs while no widget
 * is placed.
 */
// The contexts it keeps (the watch's and the last drawing's) are the application's: refresh() draws with no other.
@SuppressLint("StaticFieldLeak")
internal object ConnectWidgets : OnPreferenceDataStoreChangeListener {
    const val ACTION_REFRESH = "xyz.nekobyte.nekobox.WIDGET_REFRESH"

    // What the widgets show follows these settings.
    private val keys = setOf(
        DnsSettings.MODE,
        DnsSettings.KEEP_PROTECTION,
        Key.SERVICE_MODE,
        Key.PROFILE_ID,
        Key.FAVORITE_PROFILES,
        Key.RECENTS,
        Key.RECENT_PICKS,
        Key.APP_THEME,
        Key.NIGHT_THEME,
        Key.WIDGET_MATERIAL_YOU,
        Key.MATERIAL_YOU,
        Key.SPEED_INTERVAL,
    )

    /**
     * What the running [service] answers: its state, the profile it runs (-1 none yet) and its latest speed. A null
     * [state]: the service was started but did not answer in time, which says nothing about whether it still runs.
     */
    internal data class ServiceAnswer(
        val service: ComponentName,
        val state: BaseService.State?,
        val runningProfileId: Long,
        val speed: SpeedDisplayData?,
        val filtered: Boolean = false,
        val localProtection: Boolean = false,
    )

    /** Asks [service], started, without starting it; null when it does not answer in time. */
    suspend fun ask(app: Context, service: ComponentName, forRender: Boolean) = NekoBoxConnection.ask(app, service) {
        ServiceAnswer(
            service,
            BaseService.State.entries.getOrNull(it.state) ?: BaseService.State.Idle,
            it.runningProfileId,
            if (forRender) it.latestSpeed else null,
            filtered = forRender && it.dnsListRevision != null,
            localProtection = it.localProtection,
        )
    }

    /**
     * Asks the service that runs, without starting one: null when none was started, an answer without a state when
     * one was but none answered in time.
     */
    @VisibleForTesting
    internal var askService: suspend (Context) -> ServiceAnswer? = { app ->
        val started = NekoBoxConnection.startedServices()
        started.firstNotNullOfOrNull { ask(app, it, forRender = true) } ?: started.firstOrNull()?.let { ServiceAnswer(it, null, -1L, null) }
    }

    // The last answer a drawing got from a running service. A service that does not answer in time is drawn as it last
    // answered (connecting, when it never did), and asked again after RETRY_MS, twice that, and so on, at most
    // RETRIES times; the watch and the check stay meanwhile. Under the render lock.
    private var lastAnswer: ServiceAnswer? = null
    private var unanswered = 0
    private var retry: Job? = null

    @Volatile private var retryFired = false

    @VisibleForTesting
    internal var retryMs = 2_000L

    // One drawing at a time, across its waits for the service: an older drawing never lands after a newer one. A
    // request that a drawing begun after it covers is dropped.
    private val rendering = Mutex()
    private val requested = AtomicLong()
    private var drawnUpTo = 0L

    @VisibleForTesting
    @Volatile
    internal var lastRender: Job? = null

    // The running service, watched from this process while the widgets show it running: its process can end without a
    // state change (killed, crashed), and the widgets would go on showing it. Bound without creating it, so the
    // binding neither starts nor keeps a service.
    @VisibleForTesting
    internal val watch = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit

        override fun onServiceDisconnected(name: ComponentName?) {
            watchedBy?.let { refresh(it) }
        }
    }

    @Volatile private var watched: ComponentName? = null

    // The context the watch is bound with, which unbinds it.
    @Volatile private var watchedBy: Context? = null

    // Under the render lock.
    private fun watch(app: Context, service: ComponentName?) {
        if (service == watched && app == watchedBy) return
        watchedBy?.let { unbind(it) }
        watched = null
        watchedBy = null
        if (service == null) return
        if (bindWatch(app, Intent(Action.SERVICE).setComponent(service))) {
            watched = service
            watchedBy = app
        } else {
            // A refused binding is released all the same.
            unbind(app)
        }
    }

    private fun unbind(context: Context) {
        try {
            unbindWatch(context)
        } catch (_: IllegalArgumentException) {
        }
    }

    @VisibleForTesting
    internal var bindWatch: (Context, Intent) -> Boolean = { context, intent -> context.bindService(intent, watch, 0) }

    @VisibleForTesting
    internal var unbindWatch: (Context) -> Unit = { it.unbindService(watch) }

    // The profiles and the group the widgets show, as last drawn, and where: edits and removals of them draw again.
    @VisibleForTesting
    @Volatile
    internal var shownProfiles: Set<Long> = emptySet()

    @Volatile private var shownIn: Context? = null

    // Profiles edited or removed since the current drawing began: one it read before the edit and shows draws again.
    private val editedProfiles: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    // Runs between a drawing's reads of the profiles and its publication of what it shows.
    @VisibleForTesting
    internal var afterProfilesRead: suspend () -> Unit = {}

    @Volatile private var shownGroup = 0L

    /**
     * Follows the profiles and groups in this process: a rename or a removal of what the widgets show, and lists
     * reloaded or removed (their profiles may be gone), draw them again. Traffic counts do not.
     */
    val modelListener = ModelListener()

    class ModelListener :
        ProfileManager.Listener,
        GroupManager.Listener {
        override suspend fun onAdd(profile: ProxyEntity) = Unit

        override suspend fun onUpdated(data: TrafficData) = Unit

        override suspend fun onUpdated(data: List<TrafficData>) = Unit

        override suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean) = edited(profile.id)

        override suspend fun onRemoved(groupId: Long, profileId: Long) = edited(profileId)

        private fun edited(profileId: Long) {
            editedProfiles += profileId
            if (profileId in shownProfiles) shownIn?.let { refresh(it) }
        }

        override suspend fun groupAdd(group: ProxyGroup) = Unit

        override suspend fun groupUpdated(group: ProxyGroup) {
            if (group.id == shownGroup) shownIn?.let { refresh(it) }
        }

        override suspend fun groupRemoved(groupId: Long) {
            shownIn?.let { refresh(it) }
        }

        override suspend fun groupUpdated(groupId: Long) {
            shownIn?.let { refresh(it) }
        }
    }

    // Both processes can end, Android ending a cached app process first: then nothing is left to watch. While the
    // widgets show the service running, a check every 15 minutes draws them again, from a new process if need be.
    // Asked of WorkManager at every drawing (KEEP leaves a scheduled check as it is), so a request it did not take is
    // made again with the next one. Under the render lock.
    private fun check(app: Context, running: Boolean) {
        try {
            setCheck(app, running)
        } catch (e: IllegalStateException) {
            Logs.w("widget check", e)
        }
    }

    @VisibleForTesting
    internal var setCheck: (Context, Boolean) -> Unit = { app, running ->
        val work = WorkManager.getInstance(app)
        if (running) {
            work.enqueueUniquePeriodicWork(
                CHECK_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequest.Builder(ConnectWidgetCheck::class.java, 15, TimeUnit.MINUTES).build(),
            )
        } else {
            work.cancelUniqueWork(CHECK_WORK)
        }
    }

    private fun component(context: Context) = ComponentName(context, ConnectWidget::class.java)

    private fun ids(context: Context): IntArray = AppWidgetManager.getInstance(context).getAppWidgetIds(component(context))

    // The widgets a drawing draws.
    @VisibleForTesting
    internal var widgetIds: (Context) -> IntArray = { ids(it) }

    override fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String) {
        if (key in keys) refresh(shownIn ?: NekoBox.application)
    }

    /** From the service's process: has the app's process draw the widgets again, when any is placed. */
    @OptIn(DelicateCoroutinesApi::class)
    fun requestRefresh() {
        GlobalScope.launch(Dispatchers.Default) {
            try {
                val context = NekoBox.application
                if (placed(context, now = true).isNotEmpty()) context.sendBroadcast(Intent(ACTION_REFRESH).setComponent(component(context)))
            } catch (e: RuntimeException) {
                Logs.w("widget refresh", e)
            }
        }
    }

    /** Draws every widget again, off the main thread; [pending] finishes once that is done. */
    @OptIn(DelicateCoroutinesApi::class)
    fun refresh(context: Context, pending: BroadcastReceiver.PendingResult? = null, oldIds: IntArray? = null, newIds: IntArray? = null): Job {
        val app = context.applicationContext
        val request = requested.incrementAndGet()
        return GlobalScope.launch(Dispatchers.Default) {
            try {
                rendering.withLock {
                    // Drawings coalesce, but a deletion or restore must always commit.
                    if (oldIds == null && drawnUpTo >= request) return@withLock
                    if (oldIds != null) {
                        WidgetStyles.remap(oldIds, newIds)
                        if (newIds != null) {
                            val manager = AppWidgetManager.getInstance(app)
                            for (id in newIds) WidgetStyles.markRestored(manager, id, true)
                        }
                    }
                    val upTo = requested.get()
                    render(app)
                    drawnUpTo = upTo
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w("widget", e)
                if (oldIds != null && newIds != null) retryRedraw(app)
            } finally {
                pending?.finish()
            }
        }.also { lastRender = it }
    }

    internal val hostContext get() = shownIn ?: NekoBox.application.applicationContext

    suspend fun redraw(app: Context) = withContext(Dispatchers.IO) { rendering.withLock { render(app) } }

    private suspend fun retryRedraw(app: Context) {
        try {
            val request = OneTimeWorkRequest.Builder(ConnectWidgetCheck::class.java).build()
            WorkManager.getInstance(app).enqueueUniqueWork("widget-redraw", ExistingWorkPolicy.APPEND_OR_REPLACE, request).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w("widget retry", e)
            refresh(app)
        }
    }

    // Configuration owns the first drawing. Never finish placement after a failed publication.
    suspend fun refreshAfterSave(id: Int) = rendering.withLock {
        val app = hostContext
        val manager = AppWidgetManager.getInstance(app)
        try {
            if (WidgetStyles.pendingRestore(manager.getAppWidgetOptions(id))) WidgetStyles.markRestored(manager, id, true)
            render(app, id)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w("widget redraw", e)
            // Replace any earlier personal labels with a plain shortcut while a durable retry is pending.
            runCatching {
                val safe = RemoteViews(app.packageName, R.layout.widget_orb_only).apply {
                    setImageViewResource(R.id.widget_orb_day, R.drawable.widget_preview_orb)
                    setImageViewResource(R.id.widget_orb_night, R.drawable.widget_preview_orb)
                    setContentDescription(R.id.widget_orb, app.getString(R.string.app_name))
                    setOnClickPendingIntent(R.id.widget_orb, NekoBox.configureIntent(app))
                }
                manager.updateAppWidget(id, safe)
            }.onFailure { Logs.w("widget fallback", it) }
            retryRedraw(app)
            false
        }
    }

    // The service's process: the speed lines it posted last, and their recipients. Under the speedPosts lock.
    private val speedPosts = SpeedPosts()
    private var speedWidgets: IntArray? = null
    private var speedStyles: String? = null
    private var speedTargets = IntArray(0)

    // The widgets placed, as the service's process last asked Android: each state change and each redraw asks again,
    // the speed rounds at most every PLACED_CHECK_MS.
    @Volatile private var placedIds = IntArray(0)

    @Volatile private var placedAt = 0L

    private fun placed(context: Context, now: Boolean = false): IntArray {
        val time = SystemClock.elapsedRealtime()
        if (now || time - placedAt >= PLACED_CHECK_MS) {
            placedIds = ids(context)
            placedAt = time
        }
        return placedIds
    }

    // The service's process: the redraws the app's process reported, and up to which of them a speed post has gone out
    // since. A redraw shows the speed the app's process read; until a post follows it, unchanged or not and to every
    // widget placed by then, the widgets may show an older speed.
    private val redraws = AtomicLong()

    @Volatile private var correctedUpTo = 0L

    /**
     * From the service's process: the app's process drew the widgets again. [now] when a speed may go out at once
     * (connected, screen on); otherwise the next speed round after the screen comes on posts it.
     */
    fun redrawn(context: Context, speed: SpeedDisplayData?, now: Boolean) {
        redraws.incrementAndGet()
        if (now && speed != null) postSpeed(context, speed)
    }

    /** From the service's process, each speed round while connected with the screen on: the speed lines of the widgets. */
    fun postSpeed(context: Context, speed: SpeedDisplayData): Unit = synchronized(speedPosts) {
        try {
            val redrawn = redraws.get()
            val correcting = redrawn > correctedUpTo
            // A redraw can come with a widget placed since the ids were last asked for.
            val ids = placed(context, now = correcting)
            if (ids.isEmpty()) {
                correctedUpTo = redrawn
                return
            }
            // Room replaces the snapshot on invalidation from the editor, without a query on the speed path.
            val styles = WidgetStyles.stored
            val changed = styles != speedStyles
            if (ids !== speedWidgets || changed) {
                speedTargets = if (styles == null) ids else WidgetStyles.read(ids, styles).filterValues { it.showSpeed && !it.orbOnly }.keys.toIntArray()
                speedWidgets = ids
                speedStyles = styles
            }
            if (speedTargets.isEmpty()) {
                correctedUpTo = redrawn
                return
            }
            val lines = speedTexts(context, speed)
            if (!speedPosts.shouldPost(lines, correcting || changed)) return
            publishSpeed(context, speedTargets, lines)
            speedPosts.posted(lines)
            correctedUpTo = redrawn
        } catch (e: RuntimeException) {
            Logs.w("widget speed", e)
        }
    }

    @VisibleForTesting
    internal var publishSpeed: (Context, IntArray, Pair<String, String>) -> Unit = { context, ids, (tx, rx) ->
        val views = RemoteViews(context.packageName, R.layout.widget_connect)
        setSpeed(context, views, tx, rx)
        AppWidgetManager.getInstance(context).partiallyUpdateAppWidget(ids, views)
    }

    private fun speedTexts(context: Context, speed: SpeedDisplayData?) = (speed?.txRateProxy ?: 0L).let { context.getString(R.string.speed, Formatter.formatFileSize(context, it)) } to
        (speed?.rxRateProxy ?: 0L).let { context.getString(R.string.speed, Formatter.formatFileSize(context, it)) }

    private fun setSpeed(context: Context, views: RemoteViews, tx: String, rx: String) {
        views.setTextViewText(R.id.widget_speed, widgetSpeedLine(tx, rx))
        views.setContentDescription(R.id.widget_speed, context.getString(R.string.speed_upload, tx) + ", " + context.getString(R.string.speed_download, rx))
    }

    // The colors of one night mode, from the app's palette (or the wallpaper's), as the app's screens show them.
    private class Palette(app: Context, theme: Int, night: Boolean, materialYou: Boolean) {
        val context: Context = run {
            val config = Configuration(app.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            }
            val themed = ContextThemeWrapper(app.createConfigurationContext(config), R.style.Theme_NekoBox)
            themed.theme.apply {
                applyStyle(R.style.Theme_NekoBox, true)
                applyStyle(R.style.ThemeOverlay_NekoBox_Common, true)
            }
            Theme.applyColors(themed.theme, theme, materialYou)
            themed
        }
        private fun color(attr: Int) = context.getColorAttr(attr)
        val canvas = ColorUtils.setAlphaComponent(color(android.R.attr.colorBackground), 0xFF)
        val surface = ColorUtils.compositeColors(color(com.google.android.material.R.attr.colorSurface), canvas)

        val outline = color(com.google.android.material.R.attr.colorOutlineVariant)
        val primary = color(androidx.appcompat.R.attr.colorPrimary)
        val text = color(android.R.attr.textColorPrimary)
        val secondary = color(android.R.attr.textColorSecondary)
        val connected = color(R.attr.primaryOrTextPrimary)
        val plate = color(com.google.android.material.R.attr.colorSurfaceContainerHigh)
    }

    private class Palettes(val day: Palette, val night: Palette) {
        fun styled(style: WidgetStyle): Looks {
            val light = Look(day, style)
            return Looks(light, if (day === night) light else Look(night, style))
        }
    }

    private class Look(palette: Palette, private val style: WidgetStyle) {
        val context = palette.context

        // The launcher wallpaper is unknown. Judge contrast against the chosen color, before applying opacity.
        val canvas = ColorUtils.setAlphaComponent(style.background ?: palette.canvas, 255)
        val surface = if (style.background == null) palette.surface else canvas
        val plate = ColorUtils.setAlphaComponent(style.background ?: palette.plate, style.alpha)
        val text = when (style.ink) {
            WidgetInk.LIGHT -> Color.WHITE

            WidgetInk.DARK -> Color.BLACK

            WidgetInk.AUTO -> when {
                style.background == null && ColorUtils.calculateContrast(palette.text, canvas) >= 4.5 -> palette.text
                ColorUtils.calculateContrast(Color.WHITE, canvas) >= ColorUtils.calculateContrast(Color.BLACK, canvas) -> Color.WHITE
                else -> Color.BLACK
            }
        }
        fun readable(color: Int, background: Int = canvas): Int {
            if (style.ink != WidgetInk.AUTO) return text
            if (ColorUtils.calculateContrast(color, background) >= 4.5) return color
            if (ColorUtils.calculateContrast(text, background) >= 4.5) return text
            return if (ColorUtils.calculateContrast(Color.WHITE, background) >= 4.5) Color.WHITE else Color.BLACK
        }
        val secondary = readable(palette.secondary)
        val connected = readable(palette.connected)
        val primary = readable(palette.primary, surface)
        val selectedChip = ColorUtils.compositeColors(ColorUtils.setAlphaComponent(primary, 26), surface)
        val outline = if (style.background == null) ColorUtils.compositeColors(palette.outline, canvas) else ColorUtils.blendARGB(canvas, text, 0.3f)
        val chipOutline = if (style.background == null) ColorUtils.compositeColors(palette.outline, surface) else outline
        val orbOutline = if (style.outline) ColorUtils.setAlphaComponent(outline, style.alpha) else Color.TRANSPARENT
    }

    private class Looks(val day: Look, val night: Look) {
        fun pair(color: (Look) -> Int) = color(day) to color(night)
    }

    // The orb's pictures, drawn once per look and state.
    private val orbs = HashMap<String, Bitmap>()

    @Synchronized
    private fun orb(look: Look, state: BaseService.State, alone: Boolean): Bitmap {
        val picture = if (state == BaseService.State.Idle) BaseService.State.Stopped else state
        val density = look.context.resources.displayMetrics.density
        val size = (ORB_DP * density).toInt()
        val edge = if (alone) look.orbOutline else Color.TRANSPARENT
        return orbs.getOrPut("$size/${look.plate}/$edge/${look.secondary}/${look.text}/$picture") {
            if (orbs.size >= 16) orbs.clear()
            createBitmap(size, size).also { bitmap ->
                val canvas = Canvas(bitmap)
                val radius = size / 2f
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = look.plate }
                canvas.drawCircle(radius, radius, radius, paint)
                if (Color.alpha(edge) > 0) {
                    paint.color = edge
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = density
                    canvas.drawCircle(radius, radius, radius - density / 2, paint)
                }
                OrbRing(View(look.context)).apply {
                    offColor = look.secondary
                    dark = ColorUtils.calculateLuminance(look.text) > 0.5
                    still(picture)
                    draw(canvas, radius, radius, radius)
                }
            }
        }
    }

    private fun systemNight() = (Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun loadPalettes(app: Context): Palettes {
        // The widgets' own switch picks Dynamic for them; otherwise they follow the app, wallpaper colors included.
        val theme = if (Build.VERSION.SDK_INT >= 31 && DataStore.widgetMaterialYou) Theme.DYNAMIC else DataStore.appTheme
        val materialYou = Theme.materialYou(theme)
        val night = when {
            Theme.darkOnly(theme) -> true

            DataStore.nightTheme == 1 -> true

            DataStore.nightTheme == 2 -> false

            DataStore.nightTheme == 3 -> NekoBox.power.isPowerSaveMode

            // Following the system on Android 12 and later, the widget carries both looks and the home screen picks.
            Build.VERSION.SDK_INT >= 31 -> return Palettes(Palette(app, theme, false, materialYou), Palette(app, theme, true, materialYou))

            else -> systemNight()
        }
        return Palette(app, theme, night, materialYou).let { Palettes(it, it) }
    }

    private class Chip(val id: Long, val name: String)

    private suspend fun render(app: Context, target: Int? = null) {
        val manager = AppWidgetManager.getInstance(app)
        val ids = widgetIds(app)
        check(target == null || target in ids)
        editedProfiles.clear()
        if (ids.isEmpty()) {
            watch(app, null)
            check(app, false)
            lastAnswer = null
            answered()
            shownProfiles = emptySet()
            shownGroup = 0L
            shownIn = null
            return
        }
        // A mode change is committed in :bg. Its redraw broadcast can beat Room's invalidation.
        DataStore.configurationStore.refreshSuspend()
        val asked = askService(app)
        val answer = if (asked != null && asked.state == null) {
            retryUnanswered(app)
            lastAnswer?.takeIf { it.service == asked.service }?.copy(speed = null)
                ?: ServiceAnswer(asked.service, BaseService.State.Connecting, -1L, null)
        } else {
            answered()
            lastAnswer = asked
            asked
        }
        val state = answer?.state ?: BaseService.State.Stopped
        // Stopping, the service is still there to watch: its process can end before it reports Stopped.
        val running = state.started || state == BaseService.State.Stopping
        watch(app, answer?.service?.takeIf { running })
        check(app, running)
        // Running, the profile the service runs, also a server its group picked on its own; else the selected one. Its
        // own name and group, not the notification's title.
        // A widget can run without the app's service binding. Only the live answer knows about automatic protection.
        val localProtection = answer?.localProtection == true
        val runningId = answer?.runningProfileId?.takeIf { !localProtection && state.started && it > 0L }
        val mode = DnsSettings.selectedMode
        val styles = WidgetStyles.read(ids)
        val panels = styles.values.filterNot { it.orbOnly }
        val selected = if (mode == DnsMode.PROFILE && panels.any { it.showProfile || it.showGroup || it.showShortcuts }) {
            runningId?.let { ProfileDatabase.proxyDao.getById(it) } ?: ProfileDatabase.proxyDao.getById(DataStore.selectedProxy)
        } else {
            null
        }
        val group = selected?.takeIf { panels.any { it.showGroup } }?.let { ProfileDatabase.groupDao.getById(it.groupId) }
        val name = when (mode) {
            DnsMode.DNS_ONLY -> app.getString(R.string.dns_service_only)
            DnsMode.FULL_LOCAL -> app.getString(R.string.dns_service_full)
            DnsMode.PROFILE -> selected?.displayName() ?: app.getString(R.string.widget_no_profile)
        }
        // Pins of deleted profiles stay until the lists reload: every candidate is looked up before the chips are counted.
        val chips = if (mode == DnsMode.PROFILE && panels.any { it.showShortcuts }) {
            val order = widgetChipOrder(DataStore.favoriteProfiles, DataStore.recentPicks, selected?.groupId ?: DataStore.selectedGroup)
            widgetChipProfiles(order, ProfileDatabase.proxyDao.getEntities(order)).map { Chip(it.id, it.displayName()) }
        } else {
            emptyList()
        }
        afterProfilesRead()
        shownProfiles = chips.map { it.id }.toSet() + listOfNotNull(selected?.id)
        shownGroup = group?.id ?: 0L
        shownIn = app
        // An edit that landed after the reads above, while these profiles were not yet tracked, draws again.
        if (editedProfiles.any { it in shownProfiles }) refresh(app)
        // The speed read here can be older than one the service posted meanwhile: once drawn, the service is told to
        // post its latest (Action.WIDGET_REDRAWN).
        val speed = if (state.connected && !localProtection && DataStore.speedInterval > 0 && panels.any { it.showSpeed }) speedTexts(app, answer?.speed) else null
        val stateText = when {
            state.connected && localProtection -> R.string.dns_protection_active
            state.connected && mode == DnsMode.PROFILE && answer?.filtered == true -> R.string.dns_widget_filtered
            else -> widgetStateText(state)
        }
        val content = Content(app, state, name, group?.displayName(), selected?.id ?: 0L, chips, speed, mode, localProtection, app.getString(stateText))
        // A layout for each orientation of the home screen, picked by the widget's size in it, as a landscape/portrait
        // pair. Partial updates reach no layout of a pair (measured on Android 11 and 16) nor of a size map, so while the
        // speed lines show, a widget gets only the current orientation's layout, and a rotation draws again (NekoBox's
        // onConfigurationChanged, in the service's process too).
        val sideways = app.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        for ((id, style) in styles) {
            if (target != null && target != id) continue
            val options = manager.getAppWidgetOptions(id)
            if (style.orbOnly || WidgetStyles.pendingRestore(options)) {
                manager.updateAppWidget(id, content.views(WidgetSpec(orbOnly = true), style))
                continue
            }
            val sizes = if (Build.VERSION.SDK_INT >= 31) {
                @Suppress("DEPRECATION") // getParcelableArrayList(String, Class) arrived in Android 13.
                options.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES).orEmpty().map { it.width to it.height }
            } else {
                emptyList()
            }
            val (portrait, landscape) = widgetSizes(
                sizes,
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH),
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT),
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH),
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT),
            )
            val upright = widgetSpec(portrait.first, portrait.second, style)
            val rotated = widgetSpec(landscape.first, landscape.second, style)
            val views = when {
                upright == rotated -> content.views(upright, style)
                speed != null && style.showSpeed -> content.views(if (sideways) rotated else upright, style)
                else -> RemoteViews(content.views(rotated, style), content.views(upright, style))
            }
            manager.updateAppWidget(id, views)
        }
        if (speed != null) app.sendBroadcast(Intent(Action.WIDGET_REDRAWN).setPackage(app.packageName))
    }

    // Under the render lock.
    @OptIn(DelicateCoroutinesApi::class)
    private fun retryUnanswered(app: Context) {
        // A retry still waiting covers this drawing; one whose wait is over may be what asked for it, and the next one
        // is due.
        if (unanswered >= RETRIES || (retry?.isActive == true && !retryFired)) return
        val wait = retryMs shl unanswered++
        retryFired = false
        retry = GlobalScope.launch(Dispatchers.Default) {
            delay(wait)
            retryFired = true
            refresh(app)
        }
    }

    // Under the render lock: an answer, or no widget left, ends the retries.
    private fun answered() {
        retry?.cancel()
        retry = null
        unanswered = 0
    }

    fun preview(context: Context, style: WidgetStyle, widthDp: Float, heightDp: Float): RemoteViews {
        val chips = listOf("Oslo 01", "Paris 02", "Berlin 03", "Rome 04").mapIndexed { index, name -> Chip(index + 1L, name) }
        val sample = Content(
            context, BaseService.State.Connected, chips.first().name, context.getString(R.string.app_name), chips.first().id, chips,
            speedTexts(context, SpeedDisplayData(txRateProxy = 120_000L, rxRateProxy = 2_500_000L)),
            DnsMode.PROFILE, false, context.getString(R.string.service_connected), preview = true,
        )
        return sample.views(widgetSpec(widthDp, heightDp, style), style)
    }

    private class Content(
        val app: Context,
        val state: BaseService.State,
        val name: String,
        val group: String?,
        val selectedId: Long,
        val chips: List<Chip>,
        val speed: Pair<String, String>?,
        val mode: DnsMode,
        val localProtection: Boolean,
        val stateText: String,
        val preview: Boolean = false,
    ) {
        private val serverState = if (localProtection && state.canStop) BaseService.State.Stopped else state
        private val orbAction = app.getString(
            when {
                !serverState.canStop -> R.string.connect
                mode == DnsMode.PROFILE && DataStore.serviceMode == Key.MODE_VPN && DnsSettings.keepProtection -> R.string.dns_protection_disconnect
                else -> R.string.stop
            },
        )
        private val palettes = loadPalettes(app)
        private val styled = HashMap<WidgetStyle, Looks>()
        private val openApp by lazy { NekoBox.configureIntent(app) }
        private val taps = HashMap<Long?, PendingIntent>()

        private fun action(profileId: Long?): PendingIntent = taps.getOrPut(profileId) {
            // The drawn state is the action, part of the PendingIntent's identity: FLAG_UPDATE_CURRENT would otherwise
            // rewrite the state of a drawing still on screen while a newer one is being applied.
            val intent = Intent(app, ConnectWidgetActivity::class.java).setAction(ConnectWidgetActivity.ACTION_TAP + state.name)
            // Chips and automatic protection must also differ in identity: both tunnels report Connected.
            if (profileId != null) intent.putExtra(ConnectWidgetActivity.EXTRA_PROFILE, profileId)
            intent.data = when {
                localProtection -> Uri.fromParts(ConnectWidgetActivity.PROTECTION_SCHEME, profileId?.toString() ?: "orb", null)
                mode != DnsMode.PROFILE -> Uri.fromParts("dns", mode.name, null)
                profileId != null -> Uri.fromParts("profile", profileId.toString(), null)
                else -> null
            }
            PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        private fun RemoteViews.tint(id: Int, method: String, colors: Pair<Int, Int>) {
            if (Build.VERSION.SDK_INT >= 31 && colors.first != colors.second) setColorInt(id, method, colors.first, colors.second) else setInt(id, method, colors.first)
        }

        // A translucent color filter mixes with the white shape. Fade the tinted image instead.
        private fun RemoteViews.shape(id: Int, colors: Pair<Int, Int>, alpha: Int) {
            setViewVisibility(id, if (alpha == 0) View.GONE else View.VISIBLE)
            if (alpha == 0) return
            tint(id, "setColorFilter", colors)
            setInt(id, "setAlpha", alpha)
        }

        fun views(spec: WidgetSpec, style: WidgetStyle): RemoteViews {
            val looks = styled.getOrPut(style) { palettes.styled(style) }
            val views = RemoteViews(app.packageName, if (spec.orbOnly) R.layout.widget_orb_only else R.layout.widget_connect)
            views.setImageViewBitmap(R.id.widget_orb_day, orb(looks.day, serverState, spec.orbOnly))
            views.setImageViewBitmap(R.id.widget_orb_night, orb(looks.night, serverState, spec.orbOnly))
            val showName = mode != DnsMode.PROFILE || (style.showProfile && !spec.orbOnly)
            val description = if (showName) app.getString(R.string.widget_orb_description, orbAction, stateText, name) else "$orbAction. $stateText"
            views.setContentDescription(R.id.widget_orb, description)
            if (!preview) {
                views.setOnClickPendingIntent(R.id.widget_orb, action(null))
                views.setOnClickPendingIntent(R.id.widget_root, openApp)
            }
            if (spec.orbOnly) return views
            views.shape(android.R.id.background, looks.pair { it.canvas }, style.alpha)
            views.shape(R.id.widget_outline, looks.pair { it.outline }, if (style.outline) style.alpha else 0)
            // Clear hidden labels too: the launcher can reapply a drawing to the existing views.
            views.setViewVisibility(R.id.widget_profile, if (showName) View.VISIBLE else View.GONE)
            views.setTextViewText(R.id.widget_profile, if (showName) name else "")
            views.tint(R.id.widget_profile, "setTextColor", looks.pair { it.text })
            views.setTextViewText(R.id.widget_state, stateText)
            views.tint(R.id.widget_state, "setTextColor", looks.pair { if (serverState.connected) it.connected else it.secondary })
            val shownGroup = group?.takeIf { style.showGroup }
            views.setViewVisibility(R.id.widget_group, if (shownGroup != null) View.VISIBLE else View.GONE)
            views.setTextViewText(R.id.widget_group, shownGroup?.let { " · $it" }.orEmpty())
            views.tint(R.id.widget_group, "setTextColor", looks.pair { it.secondary })
            val shownSpeed = speed?.takeIf { style.showSpeed }
            views.setViewVisibility(R.id.widget_speed, if (shownSpeed != null) View.VISIBLE else View.GONE)
            if (shownSpeed != null) {
                setSpeed(app, views, shownSpeed.first, shownSpeed.second)
                views.tint(R.id.widget_speed, "setTextColor", looks.pair { it.secondary })
            } else {
                views.setTextViewText(R.id.widget_speed, "")
                views.setContentDescription(R.id.widget_speed, "")
            }
            listOf(R.id.widget_chips_1, R.id.widget_chips_2).forEachIndexed { row, rowId ->
                views.removeAllViews(rowId)
                val slots = if (row < spec.chipRows) chips.drop(row * spec.chipColumns).take(spec.chipColumns) else emptyList()
                views.setViewVisibility(rowId, if (slots.isEmpty()) View.GONE else View.VISIBLE)
                if (slots.isNotEmpty()) for (column in 0 until spec.chipColumns) views.addView(rowId, chip(slots.getOrNull(column), looks, style.alpha))
            }
            return views
        }

        // An empty slot keeps the row's columns, so chips line up from one row to the next.
        private fun chip(chip: Chip?, looks: Looks, alpha: Int): RemoteViews {
            val views = RemoteViews(app.packageName, R.layout.widget_chip)
            if (chip == null) {
                views.setViewVisibility(R.id.widget_chip, View.INVISIBLE)
                return views
            }
            val selected = chip.id == selectedId
            views.setTextViewText(R.id.widget_chip_text, chip.name)
            views.setContentDescription(R.id.widget_chip, app.getString(widgetChipDescription(serverState, selected), chip.name))
            val fill = looks.pair { if (selected) it.selectedChip else it.surface }
            views.tint(R.id.widget_chip_text, "setTextColor", looks.pair { it.readable(it.text, if (selected) it.selectedChip else it.surface) })
            views.shape(R.id.widget_chip_fill, fill, alpha)
            if (selected) views.setImageViewResource(R.id.widget_chip_outline, R.drawable.widget_chip_outline_selected)
            views.shape(R.id.widget_chip_outline, looks.pair { if (selected) it.primary else it.chipOutline }, alpha)
            if (!preview) views.setOnClickPendingIntent(R.id.widget_chip, action(chip.id))
            return views
        }
    }

    private const val ORB_DP = 72
    private const val CHECK_WORK = "connect-widget-check"
    private const val RETRIES = 4
    private const val PLACED_CHECK_MS = 30_000L
}
