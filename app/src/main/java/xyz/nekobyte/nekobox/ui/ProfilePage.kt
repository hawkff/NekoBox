package xyz.nekobyte.nekobox.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import xyz.nekobyte.nekobox.GroupLayout
import xyz.nekobyte.nekobox.GroupOrder
import xyz.nekobyte.nekobox.Protocols
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.aidl.TrafficData
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.fmt.tailcat.TailcatBean
import xyz.nekobyte.nekobox.group.MullvadRelays
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.byteCount
import xyz.nekobyte.nekobox.ktx.onDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.utils.PackageCache
import java.util.concurrent.atomic.AtomicLong

/** The pager tab of profiles pinned from any group. It is not a group: it never becomes the selected group. */
internal const val FAVORITES_GROUP_ID = -2L

// Header keys count down from here, below every profile ID.
private const val SECTION_ID_BASE = -100L

// A Recent row's key: its profile's, moved past every profile ID, as the same profile shows lower in its list too.
internal const val RECENT_ROW = 1L shl 48

// The key of a list's Recent fold: section keys come from trimmed names and tree keys from places, so none starts with
// a space.
private const val RECENT_KEY = " recent"

// The key of the header over the rest of a list without sections, below its Recent.
private const val ALL_KEY = " all"

/** The profile a row shows: a Recent row's, or the row's own. */
internal fun profileOf(rowKey: Long) = if (rowKey >= RECENT_ROW) rowKey - RECENT_ROW else rowKey

// Take the header along with the first card, including Countries above its first child.
private fun withHeader(rows: List<PageRow>, index: Int): Int {
    val header = rows.getOrNull(index - 1) as? HeaderRow ?: return index
    if (!header.tree && header.sectionKey != (rows[index] as? ProfileRow)?.sectionKey) return index
    val parent = rows.getOrNull(index - 2) as? HeaderRow
    return if (!header.tree && header.level > 0 && parent?.sectionKey == ProfileSections.COUNTRIES) index - 2 else index - 1
}

/** What a page of profiles asks of the screen it is on: Home, the Proxies screen or a picker. */
interface PageHost {
    val select: Boolean
    val proxies: Boolean
    val alwaysShowAddress: Boolean

    /** The profile a picker opens on, else null. */
    val selectedItemId: Long?

    /** Whether the page lists [profile]: a picker lists what it offers, Home leaves Tailcat profiles to their screen. */
    fun offers(profile: ProxyEntity): Boolean
    fun selectedProfile(): Long
    fun isRunningProfile(profileId: Long): Boolean
    fun isConnectingProfile(profileId: Long): Boolean

    /** Whether [profileId] is off the lists while its removal waits for Undo, on whichever page it was removed. */
    fun isPendingRemoval(profileId: Long): Boolean
}

/** A row of a page: a section's header or a profile. [key] is a header's negative id, a profile's id, or a Recent row's. */
@Immutable
sealed interface PageRow {
    val key: Long
}

/**
 * A list header. Nested exit countries and Mullvad cities have [level] 1. Mullvad's list ([tree])
 * also reports how many proxies [answered] a check (-1 before one) and the [best] latency.
 */
@Immutable
data class HeaderRow(
    override val key: Long,
    val sectionKey: String,
    val title: String,
    val count: Int,
    val folded: Boolean,
    val tree: Boolean = false,
    val level: Int = 0,
    val spoken: String = title,
    val answered: Int = -1,
    val best: Int = 0,
    val holdsSelected: Boolean = false,
) : PageRow

/** How a row's line of text takes its place: shown, kept empty beside a neighbor that shows one, or left out. */
enum class Slot { SHOWN, RESERVED, GONE }

/** What a test result says: nothing yet, a note, a latency, or a failure. */
enum class StatusTone { NOTE, AVAILABLE, FAILED }

/**
 * A profile as its row shows it, in the page's layout: every text made once, so a row shown again unchanged draws
 * nothing new. A [line] is a server of Mullvad's tree, its label and latency on one line.
 */
@Immutable
data class ProfileRow(
    override val key: Long,
    val id: Long,
    val name: String,
    // The profile's whole name, which a screen reader hears where a line shows a short label.
    val spokenName: String,
    val favorite: Boolean,
    val type: String?,
    val details: String,
    val middle: Slot,
    val country: String,
    val countrySlot: Slot,
    val traffic: String,
    val lifetime: String?,
    val status: String,
    val tone: StatusTone,
    // Only a failed test has more to show, its error.
    val statusOpens: Boolean,
    val canShare: Boolean,
    val canEdit: Boolean,
    val selected: Boolean,
    val running: Boolean,
    val connecting: Boolean,
    val line: Boolean,
    val recent: Boolean,
    val draggable: Boolean,
    val sectionKey: String?,
) : PageRow

/**
 * One tab's list of profiles: a group's, or Favorites. It reads the profiles, follows their changes, sorts them, puts
 * them in sections or Mullvad's tree with the list's Recent above, and gives the [rows] to show. Rows move by key while
 * dragged and are written once dropped; a removal waits for its Undo. Main thread only, apart from the reads.
 */
internal class ProfilePage(
    group: ProxyGroup,
    private val host: PageHost,
    private val scope: CoroutineScope,
    private val layoutOf: () -> Int,
) : ProfileManager.Listener,
    GroupManager.Listener {

    var group: ProxyGroup = group
        private set

    val isFavorites get() = group.id == FAVORITES_GROUP_ID

    /** The rows on show; empty until [loaded]. */
    var rows by mutableStateOf<List<PageRow>>(emptyList())
        private set
    var loaded by mutableStateOf(false)
        private set

    /** A row to bring into view, as an index of [rows], each request a new object. */
    var scrollRequest by mutableStateOf<ScrollRequest?>(null)
        private set

    class ScrollRequest(val index: Int, val animate: Boolean)

    /**
     * The layout the rows were made for. State of its own: rows that read the same in two layouts do not change, and the
     * grid still takes the new number of columns.
     */
    var layout by mutableStateOf(layoutOf())
        private set

    private val masterIds = ArrayList<Long>()
    private val masterProfiles = HashMap<Long, ProxyEntity>()

    // The rows made for each profile in this layout, by profile id; dropped when the profile or its state changes.
    private val made = HashMap<Long, ProfileRow>()
    private val pendingRemovalIds = HashSet<Long>()

    // A header keeps its key for its section, so a fold that opens rows above it does not make it a new item.
    private val headerIds = HashMap<String, Long>()
    private var nextHeaderId = SECTION_ID_BASE
    private val places = HashMap<String, MullvadRelays.Place?>()

    // Folding, picking and updating traffic need not parse every name again.
    private var sectionNames = emptyList<String>()
    private var sections = emptyList<ProfileSections.Section>()

    // Mullvad's list sorted into its tree, and the ids, names and checks it was sorted from.
    private var tree: RelayTree.Tree? = null
    private var treeKey = emptyList<Any>()

    // The country answers the rows were made with: newer answers make them again.
    private var countriesSeen = 0L

    // Favorites mixes groups, so each of its rows names the list it comes from.
    @Volatile
    private var groupNames = emptyMap<Long, String>()

    private val reloadGeneration = AtomicLong()
    private var disposed = false
    private var dragging = false
    private var pendingScrollId = 0L
    private var batching: Job? = null

    // The orders a drag gave, by profile: a row moved again keeps its last one.
    private val updated = HashMap<Long, Long>()

    init {
        ProfileManager.addListener(this)
        GroupManager.addListener(this)
        scope.launch { reloadProfiles() }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        reloadGeneration.incrementAndGet()
        batching?.cancel()
        ProfileManager.removeListener(this)
        GroupManager.removeListener(this)
    }

    private fun foldKey(sectionKey: String) = "${group.id}\t${sectionKey.replace('\n', ' ')}"

    // Keep country markers outside the space of trimmed profile names, including "+ country:de".
    private fun openFoldKey(key: String) = foldKey(if (key.startsWith(ProfileSections.COUNTRY_PREFIX)) "$key+" else "+$key")

    /** Brings [profileId] into view, opening its section; after the load when it has not loaded yet. */
    fun scrollToProfile(profileId: Long) {
        val index = rows.indexOfFirst { it is ProfileRow && it.id == profileId }
        if (index >= 0) {
            scrollRequest = ScrollRequest(withHeader(rows, index), animate = true)
        } else {
            pendingScrollId = profileId
            if (profileId in masterProfiles) submit()
        }
    }

    /** Index of the row of [profileId] in [rows], Recent's first; -1 when it does not show. */
    fun indexOf(profileId: Long) = rows.indexOfFirst { it is ProfileRow && it.id == profileId }

    /** The layout changed, on this screen or another: the rows are made again. */
    fun followLayout() {
        val now = layoutOf()
        if (now == layout) return
        layout = now
        made.clear()
        submit()
    }

    /** Recent or sections turned on or off: the rows are put together again. */
    fun rebuild() {
        made.clear()
        submit()
    }

    fun profileById(profileId: Long): ProxyEntity? = if (gone(profileId)) null else masterProfiles[profileId]

    // Deleted (heard of here), or waiting for its Undo (the screen keeps those).
    private fun gone(profileId: Long) = profileId in pendingRemovalIds || host.isPendingRemoval(profileId)

    /** The selection, the running or the connecting profile changed among [profileIds]. */
    fun refreshProfileState(profileIds: Set<Long>) {
        if (disposed) return
        val shown = profileIds.filter { it in masterProfiles }
        if (shown.isEmpty()) return
        shown.forEach(::forget)
        submit()
    }

    // Sections follow the order on show.
    private fun showsSections() = DataStore.profileSections && !isFavorites

    // Mullvad's list shows its servers by country and city, the way its servers stand, whatever the sections setting.
    private fun showsTree() = !isFavorites && MullvadRelays.isRelayList(group)

    // Favorites gathers favorites only.
    private fun showsRecent() = DataStore.recentsOn && !isFavorites

    private fun headerId(key: String) = headerIds.getOrPut(key) { nextHeaderId-- }

    private fun placeOf(profile: ProxyEntity): MullvadRelays.Place? {
        val host = profile.requireBean().serverAddress.orEmpty()
        return if (host in places) places[host] else MullvadRelays.place(host).also { places[host] = it }
    }

    /**
     * Whether rows may be dragged now: only in a group's own order, which a drag changes; not in Favorites, Mullvad's
     * tree (each update puts back the server list's order) or a picker.
     */
    fun canDrag() = !disposed && !host.select && !isFavorites && loaded && !showsTree() && group.order == GroupOrder.ORIGIN

    /** Puts the rows together from the profiles, in sections or the tree, with Recent above. */
    private fun submit() {
        if (disposed) return
        if (dragging) return
        // A removal waiting for its Undo stays out, whichever read or change brought its row here last.
        if (masterIds.any(::gone)) {
            masterIds.removeAll(::gone)
            masterProfiles.keys.removeAll(::gone)
        }
        val answers = ServerCountries.answers.get()
        if (answers != countriesSeen) {
            countriesSeen = answers
            made.clear()
        }
        // Until the first full read there is nothing whole to show.
        if (!loaded) return
        val tree = showsTree()
        val headers = HashMap<Long, HeaderRow>()
        val sectionOf = HashMap<Long, String>()
        val labels = HashMap<Long, String>()
        val ids = when {
            tree -> treeIds(headers, labels)
            showsSections() -> sectionIds(headers, sectionOf)
            else -> masterIds.toList()
        }
        val listed = withRecent(ids, tree, headers, sectionOf, labels)
        val draggable = canDrag()
        val twoColumns = layout == GroupLayout.TWO_COLUMNS
        // A server of Mullvad's tree is a line of its own, outside the grid's pairs.
        val cells = listed.indices.filter { listed[it] > 0 && listed[it] !in labels }
        // Two columns keep the cards of one grid row the same height: a card without a line its neighbor shows keeps it empty.
        val reserves = if (twoColumns && cells.isNotEmpty()) {
            buildProfileRowStamps(
                listed,
                cells.associate { listed[it] to 0 },
                2,
                cells,
                sections = sectionOf,
                hasCountryRow = { key -> masterProfiles[profileOf(key)]?.let { rowCountry(it) != null } == true },
            ) { key -> masterProfiles[profileOf(key)]?.let(::hasMiddleRow) == true }
        } else {
            emptyMap()
        }
        val built = listed.mapNotNull { key ->
            headers[key] ?: run {
                val profile = masterProfiles[profileOf(key)] ?: return@run null
                val reserve = reserves[key]
                rowOf(profile, key, labels[key], reserve?.reserveMiddleRow == true, reserve?.reserveCountryRow == true, draggable && key < RECENT_ROW, sectionOf[key])
            }
        }
        rows = built
        val target = pendingScrollId.takeIf { it != 0L }?.let { id -> built.indexOfFirst { it is ProfileRow && it.id == id } }?.takeIf { it >= 0 }
        if (target != null) {
            pendingScrollId = 0L
            scrollRequest = ScrollRequest(withHeader(built, target), animate = true)
        }
    }

    private fun sectionFolds(): Set<String> {
        val folds = DataStore.foldedSections
        val old = foldKey(ProfileSections.REST)
        if (old !in folds) return folds
        val key = ProfileSections.legacyFold(sectionNames, sections) ?: return folds
        DataStore.updateFoldedSections { if (old in it) it - old + foldKey(key) else it }
        return DataStore.foldedSections
    }

    private fun sectionIds(headers: MutableMap<Long, HeaderRow>, sectionOf: MutableMap<Long, String>): List<Long> {
        val names = masterIds.map { masterProfiles.getValue(it).displayName() }
        if (names != sectionNames) {
            sections = ProfileSections.of(names)
            sectionNames = names
        }
        if (sections.isEmpty()) return masterIds.toList()
        val folds = sectionFolds()
        val jump = if (pendingScrollId == 0L) -1 else masterIds.indexOf(pendingScrollId)
        val selected = host.selectedItemId ?: host.selectedProfile()
        return buildList {
            fun profiles(indexes: List<Int>, key: String) {
                for (index in indexes) {
                    val id = masterIds[index]
                    sectionOf[id] = key
                    add(id)
                }
            }
            for (section in sections) {
                val key = section.key
                val id = headerId(key)
                val title = section.title ?: app.getString(if (section.allFlags) R.string.profile_section_countries else R.string.profile_section_other)
                var folded = foldKey(key) in folds
                if (folded && jump in section.members) {
                    DataStore.updateFoldedSections { it - foldKey(key) }
                    folded = false
                }
                headers[id] = HeaderRow(id, key, title, section.members.size, folded)
                add(id)
                if (folded) continue
                if (!section.allFlags) {
                    profiles(section.members, key)
                    continue
                }
                for ((code, exits) in section.countries) {
                    if (exits.size == 1) {
                        profiles(exits, key)
                        continue
                    }
                    val country = ProfileSections.COUNTRY_PREFIX + code
                    val holds = exits.any { masterIds[it] == selected }
                    var open = isOpen(country, holds, folds)
                    if (!open && jump in exits) {
                        DataStore.updateFoldedSections { it - foldKey(country) + openFoldKey(country) }
                        open = true
                    }
                    val child = headerId(country)
                    val label = ProfileWords.countryLabel(code)
                    headers[child] = HeaderRow(child, country, label, exits.size, !open, level = 1, spoken = label.substringAfter(' '), holdsSelected = holds)
                    add(child)
                    if (open) profiles(exits, country)
                }
            }
        }
    }

    private fun isOpen(key: String, byDefault: Boolean, folds: Set<String>) = when {
        openFoldKey(key) in folds -> true
        foldKey(key) in folds -> false
        else -> byDefault
    }

    /** [ids] after the list's Recent fold, when it has one: its header, then its rows unless folded. */
    private fun withRecent(
        ids: List<Long>,
        tree: Boolean,
        headers: MutableMap<Long, HeaderRow>,
        sectionOf: MutableMap<Long, String>,
        labels: MutableMap<Long, String>,
    ): List<Long> {
        if (!showsRecent()) return ids
        val recent = recentRows(DataStore.recentPicks[group.id].orEmpty(), host.selectedProfile(), masterProfiles.keys, DataStore.RECENTS_PER_LIST)
        if (recent.isEmpty()) return ids
        val folds = DataStore.foldedSections
        val headerId = headerId(RECENT_KEY)
        val folded = foldKey(RECENT_KEY) in folds
        headers[headerId] = HeaderRow(headerId, RECENT_KEY, app.getString(R.string.recent), recent.size, folded, tree = tree)
        return buildList(ids.size + recent.size + 2) {
            add(headerId)
            if (!folded) {
                for (id in recent) {
                    val row = id + RECENT_ROW
                    sectionOf[row] = RECENT_KEY
                    // In Mullvad's tree a line names its server whole: no country or city stands above it here.
                    if (tree) labels[row] = masterProfiles.getValue(id).displayName()
                    add(row)
                }
            }
            // Sections and countries head the rest of their lists; a list without them gets All, so its rows do not read
            // as Recent's and two columns start a new row.
            if (ids.firstOrNull()?.let { it > 0 } == true) {
                val allId = headerId(ALL_KEY)
                var allFolded = foldKey(ALL_KEY) in folds
                // A jump to a profile opens All, as it opens a section or a country.
                if (allFolded && pendingScrollId in ids) {
                    DataStore.updateFoldedSections { it - foldKey(ALL_KEY) }
                    allFolded = false
                }
                headers[allId] = HeaderRow(allId, ALL_KEY, app.getString(R.string.recent_all), ids.size, allFolded)
                ids.forEach { sectionOf[it] = ALL_KEY }
                add(allId)
                if (!allFolded) addAll(ids)
            } else {
                addAll(ids)
            }
        }
    }

    /**
     * Mullvad's list as countries and cities: the headers into [headers], each server's label into [labels]. A fold the
     * user made is kept as "key" and an opening as "+key"; without either, a header takes its default.
     */
    private fun treeIds(headers: MutableMap<Long, HeaderRow>, labels: MutableMap<Long, String>): List<Long> {
        // A jump to a proxy opens its country and city for good, or Other for one added by hand.
        masterProfiles[pendingScrollId]?.let { target ->
            val opened = placeOf(target)?.let { listOf(it.country, "${it.country}-${it.city}") } ?: listOf(RelayTree.REST)
            DataStore.updateFoldedSections { folds -> folds - opened.map(::foldKey).toSet() + opened.map(::openFoldKey) }
        }
        val folds = DataStore.foldedSections
        val selected = masterIds.firstOrNull { it == host.selectedProfile() } ?: 0L
        // The tree follows the list's order and each proxy's name, check and selection.
        val key = buildList {
            add(selected)
            for (id in masterIds) {
                masterProfiles.getValue(id).let {
                    add(id)
                    add(it.displayName())
                    // Its relay's address too: a proxy moved to another city moves in the tree.
                    add(it.requireBean().serverAddress.orEmpty())
                    add(it.status)
                    add(it.ping)
                }
            }
        }
        val sorted = tree?.takeIf { key == treeKey } ?: run {
            val servers = masterIds.map { id -> masterProfiles.getValue(id).let { RelayTree.Server(id, placeOf(it), it.displayName(), it.status, it.ping) } }
            RelayTree.group(servers, selected, { MullvadRelays.countryName(it) }, app.getString(R.string.profile_section_other)).also {
                tree = it
                treeKey = key
            }
        }
        val entries = RelayTree.show(sorted) { key, byDefault -> isOpen(key, byDefault, folds) }
        return entries.map { entry ->
            when (entry) {
                is RelayTree.Header -> headerId(entry.key).also { id ->
                    headers[id] = HeaderRow(
                        id, entry.key, entry.title, entry.count, !entry.open,
                        tree = true, level = entry.level, spoken = entry.spoken,
                        answered = entry.answered, best = entry.best, holdsSelected = entry.holdsSelected,
                    )
                }

                is RelayTree.Row -> entry.id.also { id -> entry.label?.let { labels[id] = it } }
            }
        }
    }

    fun toggleSection(header: HeaderRow) {
        val key = foldKey(header.sectionKey)
        DataStore.updateFoldedSections { folds ->
            if (header.tree || header.level > 0) {
                // A country containing the selection opens by default. Keep explicit choices either way.
                val opened = openFoldKey(header.sectionKey)
                folds - key - opened + if (header.folded) opened else key
            } else if (key in folds) {
                folds - key
            } else {
                folds + key
            }
        }
        submit()
    }

    // Where a checked proxy left from, on the Proxies screen.
    private fun exitOf(profile: ProxyEntity) = DataStore.proxyExits[profile.id]?.takeIf { host.proxies }

    // The country under the name: of the address a checked proxy leaves from, else of the server's address.
    private fun rowCountry(profile: ProxyEntity): String? {
        val exit = exitOf(profile) ?: return ProfileWords.country(profile)
        return ProfileWords.countryOf(exit)
    }

    // The address under the name, when settings ask for it; a nameless profile already shows it as its name. A checked
    // proxy shows the address it leaves from instead, and a Tailcat profile its name and apps.
    private fun rowAddress(profile: ProxyEntity) = (profile.requireBean() as? TailcatBean)?.let(::tailcatLine)
        ?: exitOf(profile)?.let { app.getString(R.string.proxies_exit, it) }
        ?: profile.displayAddress().takeIf { host.alwaysShowAddress && !profile.requireBean().name.isNullOrBlank() }

    // server.tailcat and who may use it: one app by its name (once the installed apps are read), or how many.
    private fun tailcatLine(bean: TailcatBean): String {
        val apps = bean.apps.orEmpty()
        val who = when {
            apps.isEmpty() -> app.getString(R.string.tailcat_apps_none)
            apps.size == 1 -> if (PackageCache.loaded.isLocked) apps.single() else PackageCache.loadLabel(apps.single())
            else -> app.resources.getQuantityString(R.plurals.route_words_apps, apps.size, apps.size)
        }
        return "${TailcatBean.SERVER_NAME} · $who"
    }

    // In Favorites, the list a row comes from.
    private fun rowList(profile: ProxyEntity) = if (isFavorites) groupNames[profile.groupId] else null

    // Two columns give the country a row of its own, so the middle row holds the address alone.
    private fun hasMiddleRow(profile: ProxyEntity): Boolean {
        val showTraffic = profile.rx + profile.tx != 0L
        val middle = if (layout == GroupLayout.TWO_COLUMNS) {
            listOfNotNull(rowList(profile), rowAddress(profile)).joinToString(" · ")
        } else {
            listOfNotNull(rowList(profile), rowCountry(profile), rowAddress(profile)).joinToString(" · ")
        }
        return !((!showTraffic || profile.status <= 0) && middle.isBlank())
    }

    /** The row of [profile] under [key]; [label] names a line of Mullvad's tree. */
    private fun rowOf(profile: ProxyEntity, key: Long, label: String?, reserveMiddle: Boolean, reserveCountry: Boolean, draggable: Boolean, sectionKey: String?): ProfileRow {
        val base = made[key] ?: makeRow(profile, key, label).also { made[key] = it }
        return base.copy(
            middle = slotOf(base, reserveMiddle),
            countrySlot = if (layout != GroupLayout.TWO_COLUMNS || label != null) {
                Slot.GONE
            } else if (base.country.isNotEmpty()) {
                Slot.SHOWN
            } else if (reserveCountry) {
                Slot.RESERVED
            } else {
                Slot.GONE
            },
            draggable = draggable,
            sectionKey = sectionKey,
        )
    }

    // The made row says SHOWN or GONE for its own line; RESERVED comes from its neighbor.
    private fun slotOf(row: ProfileRow, reserve: Boolean) = when {
        row.middle == Slot.SHOWN -> Slot.SHOWN
        reserve -> Slot.RESERVED
        else -> Slot.GONE
    }

    private fun makeRow(profile: ProxyEntity, key: Long, label: String?): ProfileRow {
        val line = label != null
        val favorite = !isFavorites && profile.id in DataStore.favoriteSet
        val showTraffic = !line && profile.rx + profile.tx != 0L
        var traffic = if (showTraffic) app.getString(R.string.traffic, app.byteCount(profile.tx), app.byteCount(profile.rx)) else ""
        val list = if (line) null else rowList(profile)
        val country = if (line) null else rowCountry(profile)
        val address = if (line) null else rowAddress(profile)
        // Two columns give the country a row of its own, so the address keeps the card's width.
        val stacked = layout == GroupLayout.TWO_COLUMNS
        val details = if (stacked) listOfNotNull(list, address).joinToString(" · ") else listOfNotNull(list, country, address).joinToString(" · ")
        // A compact row keeps the traffic on its second line; a card without a test result shows it in the result's place.
        val compact = layout == GroupLayout.COMPACT
        var status = ""
        var tone = StatusTone.NOTE
        when {
            profile.status <= 0 -> if (showTraffic && !compact) {
                status = traffic
                traffic = ""
            }

            profile.status == 1 -> {
                status = app.getString(R.string.available, profile.ping)
                tone = StatusTone.AVAILABLE
            }

            else -> {
                tone = StatusTone.FAILED
                status = if (profile.status == 3) {
                    val err = profile.error ?: "<?>"
                    Protocols.genFriendlyMsg(err).let { if (it != err) it else app.getString(R.string.unavailable) }
                } else {
                    profile.error.orEmpty()
                }
            }
        }
        // While the service runs, why a Tailcat profile does not serve its apps outweighs its last test.
        val reason = TailcatRowStates.reasons[profile.id]
        if (reason != null) {
            status = reason
            tone = StatusTone.FAILED
        }
        val middleEmpty = details.isBlank() && traffic.isEmpty()
        return ProfileRow(
            key = key,
            id = profile.id,
            name = label ?: profile.displayName(),
            spokenName = profile.displayName(),
            favorite = favorite,
            type = if (line) null else ProfileWords.connection(profile),
            details = details,
            middle = if (line || middleEmpty) Slot.GONE else Slot.SHOWN,
            country = country.orEmpty(),
            countrySlot = Slot.GONE,
            traffic = traffic,
            lifetime = if (!line && profile.lifetimeRx + profile.lifetimeTx > 0L) app.getString(R.string.lifetime_traffic, app.byteCount(profile.lifetimeTx), app.byteCount(profile.lifetimeRx)) else null,
            status = status,
            tone = tone,
            statusOpens = profile.status == 3 && reason == null,
            canShare = profile.type != ProxyEntity.TYPE_CHAIN,
            canEdit = profile.haveSettings(),
            selected = host.selectedProfile() == profile.id,
            running = host.isRunningProfile(profile.id),
            connecting = host.isConnectingProfile(profile.id),
            line = line,
            recent = key >= RECENT_ROW,
            draggable = false,
            sectionKey = null,
        )
    }

    /** Whether the rows [from] and [to] are profiles of one section, where a drag may drop. */
    private fun sameSection(from: ProfileRow, to: ProfileRow) = from.sectionKey == to.sectionKey && from.draggable && to.draggable

    fun beginDrag() {
        if (!canDrag()) return
        reloadGeneration.incrementAndGet()
        batching?.cancel()
        dragging = true
        // The group and order of every row as the drag found them: the drop writes only over the same.
        dragOrigin = masterProfiles.mapValues { (_, profile) -> profile.groupId to profile.userOrder }
    }

    private var dragOrigin = emptyMap<Long, Pair<Long, Long>>()

    /** The row [key] takes the place of the row [to] in its section; false when it may not. */
    fun move(key: Long, to: Long): Boolean {
        if (!dragging) return false
        val from = rows.indexOfFirst { it.key == key }
        val target = rows.indexOfFirst { it.key == to }
        if (from < 0 || target < 0 || from == target) return false
        val moved = rows[from] as? ProfileRow ?: return false
        val other = rows[target] as? ProfileRow ?: return false
        if (!sameSection(moved, other)) return false
        val profiles = rows.map { (it as? ProfileRow)?.let { row -> masterProfiles[row.id] } }
        // A profile removed meanwhile is still on show until the drop: such a move is not made.
        val path = if (from < target) from..target else target..from
        if (path.any { profiles[it] == null }) return false
        // The moved rows trade their orders, in every layout: profiles the list does not show (folded away, or Tailcat's on
        // Home) keep theirs, so no two profiles end up with one order.
        val step = if (from < target) 1 else -1
        var previous = profiles[from]!!.userOrder
        var i = from
        while (i != target) {
            val next = profiles[i + step]!!
            val order = next.userOrder
            next.userOrder = previous
            updated[next.id] = previous
            previous = order
            i += step
        }
        profiles[from]!!.userOrder = previous
        updated[profiles[from]!!.id] = previous
        rows = rows.toMutableList().apply { add(target, removeAt(from)) }
        masterIds.sortBy { masterProfiles[it]?.userOrder ?: Long.MAX_VALUE }
        return true
    }

    /**
     * The drag ended: the list is read again, after the orders it gave are written. They are written only while the moved
     * rows still have the group and the order the drag started from (checked in the write's transaction): a subscription
     * update stored meanwhile wins, and the drag is undone by the read.
     */
    fun commitMove() {
        if (!dragging) return
        dragging = false
        val orders = HashMap(updated)
        updated.clear()
        val origin = dragOrigin
        dragOrigin = emptyMap()
        val groupId = group.id
        // One drop after another, in their order; a failed write does not stop the next drop.
        val previous = writes
        writes = runOnDefaultDispatcher {
            previous?.join()
            if (orders.isNotEmpty()) {
                try {
                    ProfileDatabase.instance.runInTransaction {
                        val now = ProfileDatabase.proxyDao.getEntities(orders.keys.toList()).associateBy { it.id }
                        val same = orders.keys.all { id -> now[id]?.let { it.groupId == groupId && origin[id] == (it.groupId to it.userOrder) } == true }
                        if (same) ProfileDatabase.proxyDao.updateOrders(orders)
                    }
                } catch (e: Exception) {
                    Logs.w(e)
                }
            }
            reloadProfiles()
        }
    }

    private var writes: Job? = null

    /** Takes [profileId] off the list while its removal waits for Undo; its place and profile, or null. */
    fun removeById(profileId: Long): Pair<Int, ProxyEntity>? {
        if (disposed || gone(profileId)) return null
        val index = rows.indexOfFirst { it is ProfileRow && it.id == profileId }
        val profile = masterProfiles[profileId] ?: return null
        if (index < 0) return null
        reloadGeneration.incrementAndGet()
        masterIds.remove(profileId)
        masterProfiles.remove(profileId)
        submit()
        return index to profile
    }

    /** A removal was taken back, ended without Undo, or failed: the list is read again. */
    fun reread() {
        if (!disposed) scope.launch { reloadProfiles() }
    }

    private fun sortMaster() {
        val sorted = if (isFavorites) {
            // In the order they were pinned.
            val order = DataStore.favoriteProfiles.withIndex().associate { it.value to it.index }
            masterProfiles.values.sortedBy { order[it.id] ?: Int.MAX_VALUE }
        } else {
            when (group.order) {
                // Ties keep the group's own order.
                GroupOrder.BY_NAME -> masterProfiles.values.sortedWith(compareBy({ it.displayName() }, { it.userOrder }))

                GroupOrder.BY_DELAY -> masterProfiles.values.sortedWith(compareBy({ if (it.status == 1) it.ping else 114514 }, { it.userOrder }))

                else -> masterProfiles.values.sortedBy { it.userOrder }
            }
        }
        masterIds.clear()
        sorted.mapTo(masterIds) { it.id }
    }

    // Changes that come in bursts (a test, an update) are put together once they pause.
    private fun scheduleSubmit() {
        if (batching?.isActive == true) return
        batching = scope.launch {
            delay(50)
            sortMaster()
            submit()
        }
    }

    /**
     * A change came in: a read begun before it is dropped, as it may not hold it. Before the first read has shown, the
     * list is read again whole instead, so the change does not stand in for it.
     */
    private fun changed(): Boolean {
        if (loaded) {
            reloadGeneration.incrementAndGet()
            return true
        }
        scope.launch { reloadProfiles() }
        return false
    }

    // A change to a profile: its rows are made again, in Recent too.
    private fun forget(profileId: Long) {
        made.remove(profileId)
        made.remove(profileId + RECENT_ROW)
    }

    override suspend fun onAdd(profile: ProxyEntity) {
        if (profile.groupId != group.id || !onMainDispatcher { host.offers(profile) }) return
        onDefaultDispatcher { ServerCountries.lookUp(listOf(ProfileWords.serverIp(profile))) }
        onMainDispatcher {
            if (disposed) return@onMainDispatcher
            if (!changed()) return@onMainDispatcher
            masterProfiles[profile.id] = profile
            forget(profile.id)
            scheduleSubmit()
        }
    }

    override suspend fun onUpdated(profile: ProxyEntity, noTraffic: Boolean) {
        if ((profile.groupId != group.id && !isFavorites) || !onMainDispatcher { host.offers(profile) }) return
        onDefaultDispatcher { ServerCountries.lookUp(listOf(ProfileWords.serverIp(profile))) }
        onMainDispatcher {
            if (disposed || gone(profile.id)) return@onMainDispatcher
            if (isFavorites && profile.id !in masterProfiles) return@onMainDispatcher
            if (!changed()) return@onMainDispatcher
            val old = masterProfiles[profile.id]
            if (noTraffic && old != null) {
                profile.rx = old.rx
                profile.tx = old.tx
            }
            masterProfiles[profile.id] = profile
            forget(profile.id)
            scheduleSubmit()
        }
    }

    override suspend fun onUpdated(data: TrafficData) = onUpdated(listOf(data))

    override suspend fun onUpdated(data: List<TrafficData>) {
        try {
            onMainDispatcher {
                if (disposed) return@onMainDispatcher
                val changed = HashSet<Long>()
                for (traffic in data) {
                    val profile = masterProfiles[traffic.id] ?: continue
                    if (profile.rx == traffic.rx && profile.tx == traffic.tx) continue
                    profile.rx = traffic.rx
                    profile.tx = traffic.tx
                    forget(traffic.id)
                    changed += traffic.id
                }
                if (changed.isNotEmpty()) showTraffic(changed)
            }
        } catch (e: Exception) {
            Logs.w(e)
        }
    }

    // Traffic comes every second and moves no row: only its own rows are made again, unless the list has to be.
    private fun showTraffic(profiles: Set<Long>) {
        val patched = if (dragging || ServerCountries.answers.get() != countriesSeen) {
            null
        } else {
            patchedRows(rows, profiles) { row ->
                makeRow(masterProfiles.getValue(row.id), row.key, row.name.takeIf { row.line }).also { made[row.key] = it }
            }
        }
        if (patched == null) submit() else rows = patched
    }

    override suspend fun onRemoved(groupId: Long, profileId: Long) {
        if (groupId != group.id && !isFavorites) return
        onMainDispatcher {
            if (disposed) return@onMainDispatcher
            if (!changed()) return@onMainDispatcher
            pendingRemovalIds.add(profileId)
            masterIds.remove(profileId)
            masterProfiles.remove(profileId)
            submit()
            // The group's others were renumbered: read their stored orders, which the next drag checks against.
            if (!isFavorites) scope.launch { reloadProfiles() }
        }
    }

    override suspend fun groupAdd(group: ProxyGroup) = Unit
    override suspend fun groupRemoved(groupId: Long) = Unit

    // Favorites shows profiles of every group, so any group's update can change it.
    override suspend fun groupUpdated(group: ProxyGroup) {
        if (isFavorites) return reloadProfiles()
        if (group.id != this.group.id) return
        onMainDispatcher { this@ProfilePage.group = group }
        reloadProfiles()
    }

    override suspend fun groupUpdated(groupId: Long) {
        if (isFavorites) return reloadProfiles()
        if (groupId != group.id) return
        val stored = ProfileDatabase.groupDao.getById(groupId) ?: return
        onMainDispatcher { group = stored }
        reloadProfiles()
    }

    suspend fun reloadProfiles() {
        val generation = reloadGeneration.incrementAndGet()
        if (!isFavorites) {
            // A newer reload may have put a newer group in place meanwhile.
            onDefaultDispatcher { ProfileDatabase.groupDao.getById(group.id) }?.let { stored ->
                onMainDispatcher { if (!disposed && generation == reloadGeneration.get()) group = stored }
            }
        }
        val groupId = group.id
        val favorites = isFavorites
        val profiles = onDefaultDispatcher {
            val read = if (favorites) {
                val ids = DataStore.favoriteProfiles
                groupNames = ProfileDatabase.groupDao.allGroups().associate { it.id to it.displayName() }
                ProfileDatabase.proxyDao.getEntities(ids).sortedBy { ids.indexOf(it.id) }
            } else {
                ProfileDatabase.proxyDao.getByGroup(groupId)
            }
            // The countries of where checked proxies leave from too, so their rows have them at once.
            val exits = DataStore.proxyExits.let { known -> read.mapNotNull { known[it.id] } }
            ServerCountries.lookUp(read.map(ProfileWords::serverIp) + exits)
            read
        }
        onMainDispatcher {
            if (disposed || generation != reloadGeneration.get()) return@onMainDispatcher
            // A drag under way moves the rows on show: its drop reads again.
            if (dragging) return@onMainDispatcher
            batching?.cancel()
            masterProfiles.clear()
            for (profile in profiles) if (!gone(profile.id) && host.offers(profile)) masterProfiles[profile.id] = profile
            made.clear()
            sortMaster()
            val first = !loaded
            loaded = true
            // A jump asked for before the first read (a search result) is shown by it, instead of the selection.
            val jumped = pendingScrollId != 0L
            submit()
            // The open page shows its selected profile at first, unless its section is folded; others start at the top.
            if (first && !jumped) {
                val selected = host.selectedItemId ?: host.selectedProfile()
                val index = indexOf(selected)
                if (index >= 0) scrollRequest = ScrollRequest(withHeader(rows, index), animate = false)
            }
        }
    }
}

// While urltest drives the running group, a manual pick inside it has nothing to act on. Reads the profiles.
// [runningProfileId] is the profile the service runs; a process started since the connection has no current profile
// of its own, so the widget passes the service's answer.
internal fun runningGroupSelectsAutomatically(groupId: Long, runningProfileId: Long = DataStore.currentProfile): Boolean {
    val running = ProfileDatabase.proxyDao.getById(runningProfileId) ?: return false
    val group = ProfileDatabase.groupDao.getById(groupId) ?: return false
    return running.groupId == groupId && group.isSelector && group.autoSelect
}
