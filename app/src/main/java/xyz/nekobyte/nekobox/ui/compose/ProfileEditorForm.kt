package xyz.nekobyte.nekobox.ui.compose

import android.content.DialogInterface
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.annotation.XmlRes
import androidx.appcompat.app.AlertDialog
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceDataStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.nekobyte.nekobox.GroupType
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.NekoBox
import xyz.nekobyte.nekobox.QuickToggleShortcut
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.GroupManager
import xyz.nekobyte.nekobox.database.ProfileDatabase
import xyz.nekobyte.nekobox.database.ProfileManager
import xyz.nekobyte.nekobox.database.ProxyEntity
import xyz.nekobyte.nekobox.database.ProxyGroup
import xyz.nekobyte.nekobox.database.TailscaleTarget
import xyz.nekobyte.nekobox.database.preference.OnPreferenceDataStoreChangeListener
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.runOnMainDispatcher
import xyz.nekobyte.nekobox.ui.AlertDialogFragment
import xyz.nekobyte.nekobox.ui.Empty
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.SettingKind
import xyz.nekobyte.nekobox.ui.ThemedActivity
import xyz.nekobyte.nekobox.ui.profile.ConfigEditActivity
import xyz.nekobyte.nekobox.ui.profile.ProfileSettingsActivity
import xyz.nekobyte.nekobox.ui.profile.ProfileSettingsActivity.ProfileIdArg
import xyz.nekobyte.nekobox.ui.readSettingsSchema
import xyz.nekobyte.nekobox.ui.showChoiceDialog

/**
 * A profile's editor in the house editor form, its fields read from the profile's [schema] (the res/xml file the View
 * editors were built from), so each protocol keeps its fields, their order and their labels; what few need is
 * [folded] under More options. The draft is DataStore.profileCacheStore, which [init] fills from the bean and [serialize]
 * reads back. A recreation finds it there; the end of the process takes it, so the saved state keeps it too, all but the
 * [secrets]: after a restore the profile is read again, the draft laid over it, and a secret edited before is marked to be
 * entered again. A field's error, under it, keeps Save from running. Nothing is stored until Save, which writes only what
 * the form changed; leaving with changes asks first.
 */
abstract class ProfileEditorActivity<T : AbstractBean> :
    ThemedActivity(),
    OnPreferenceDataStoreChangeListener {

    abstract fun createEntity(): T

    /** The bean into the draft; off the main thread. */
    abstract fun T.init()

    /** The draft into the bean. */
    abstract fun T.serialize()

    /** The profile's schema: its fields in order, by their keys in the draft. */
    @get:XmlRes
    protected abstract val schema: Int

    /** Fields that hold passwords and keys: masked, and never in the saved state. */
    protected open val secrets: Set<String> get() = emptySet()

    /** Secrets that cannot be shown, not even on request. */
    protected open val concealed: Set<String> get() = emptySet()

    /** Fields, or whole categories by their keys, under More options; it opens when one of them is in use. */
    protected open val folded: Set<String> get() = emptySet()

    /** Fields that take a whole number, and the numbers they take. */
    protected open val numbers: Map<String, IntRange> get() = emptyMap()

    protected open val multiline: Set<String> get() = emptySet()

    /** Keys of the draft that no field of the schema holds, such as a picked app list: kept in the saved state too. */
    protected open val draftKeys: Set<String> get() = emptySet()

    @get:StringRes
    protected open val editorTitle: Int get() = R.string.profile_config

    /** Whether the menu offers the profile's custom JSON and a shortcut that connects it. */
    protected open val offersCustomJson: Boolean get() = true

    /** Whether the field [key] shows; one that does not is not checked either. Read from the draft, as the form draws. */
    protected open fun shown(key: String): Boolean = true

    /** What is wrong with [value] in the field [key], shown under it; null when nothing is. */
    protected open fun problem(key: String, value: String): String? = null

    /** What keeps the draft as a whole from being stored, said on Save; null when nothing does. */
    protected open fun draftProblem(): String? = null

    /** What keeps [bean], the form merged into the profile as it is now, from being stored; null when nothing does. */
    protected open fun mergedProblem(bean: T): String? = null

    /** Draws [item] its own way; false to leave it to the form. */
    @Composable
    internal open fun drawField(item: SettingItem): Boolean = false

    /** What the form shows after the schema's fields. */
    @Composable
    protected open fun Footer() {}

    /** After a restore laid the saved draft over the profile, off the main thread. */
    protected open suspend fun restored() {}

    /** The draft is on screen; on the main thread. */
    protected open fun onReady() {}

    /** The Tailscale node this editor loaded, as it was then; null for any other profile. Delete removes only it. */
    open val tailscaleTarget: TailscaleTarget? get() = null

    /** Whether an action on the stored profile is under way, which then offers no Delete. */
    protected var busy by mutableStateOf(false)

    /** The draft is on screen, and Save and Back act on it. */
    var ready by mutableStateOf(false)
        private set

    // Bumped by every change of the draft, so the form reads it again.
    private var revision by mutableIntStateOf(0)
    private val dropped = mutableStateListOf<String>()
    private var more by mutableStateOf(false)
    private var storedShown by mutableStateOf(false)
    private var canMove by mutableStateOf(false)
    private var moveTargets: List<ProxyGroup> = emptyList()

    // The saved state of a draft being restored, passed on as it came while it is not back yet.
    private var restoring: Bundle? = null
    private val waiting = ArrayList<() -> Unit>()

    /** A save is under way: the form takes no edits and offers no actions, and another save waits for it to end. */
    protected var saving by mutableStateOf(false)
    private val loaded by viewModels<LoadedProfile>()
    private val items by lazy { readSettingsSchema(this, schema) }

    // The stored profile; a new one has none. Read off the main thread.
    private val storedProfile = lazy { DataStore.editingId.takeIf { it != 0L }?.let { ProfileDatabase.proxyDao.getById(it) } }
    val proxyEntity by storedProfile

    /** The draft's text under [key], read so that the form draws again when it changes. */
    fun text(key: String): String {
        watch()
        return DataStore.profileCacheStore.getString(key).orEmpty()
    }

    fun flag(key: String): Boolean {
        watch()
        return DataStore.profileCacheStore.getBoolean(key, false)
    }

    fun put(key: String, value: String) = DataStore.profileCacheStore.putString(key, value)

    fun put(key: String, value: Boolean) = DataStore.profileCacheStore.putBoolean(key, value)

    private fun watch() = revision

    override fun canSwipeBack() = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        customJsonKey = savedInstanceState?.getString(CUSTOM_JSON)
        onBackPressedDispatcher.addCallback(this) { whenReady { if (DataStore.dirty) askToSave() else finish() } }
        setContent { NekoTheme { Screen() } }
        val kept = savedInstanceState?.takeIf { it.getString(DRAFT_STORE) == DataStore.profileCacheStoreId }
        if (kept != null && loaded.original != null) {
            // Recreated in this process: the draft is still in the store.
            more = kept.getBoolean(MORE)
            kept.getStringArrayList(PENDING)?.let(dropped::addAll)
            start()
            runOnDefaultDispatcher {
                proxyEntity?.let(::readMoveTargets)
                onMainDispatcher { storedShown = proxyEntity != null }
            }
            return
        }
        restoring = savedInstanceState?.takeIf { it.containsKey(DRAFT) }
        load()
    }

    // A fresh open, or a restore in a new process: the bean into the draft, then the saved draft over it.
    private fun load() {
        val editingId = intent.getLongExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, 0L)
        DataStore.editingId = editingId
        val restore = restoring
        lifecycleScope.launch {
            val bean = withContext(Dispatchers.Default) {
                if (editingId == 0L) {
                    DataStore.editingGroup = intent.getLongExtra(ProfileSettingsActivity.EXTRA_GROUP_ID, 0L).takeIf { it > 0L }
                        ?: if (intent.hasExtra(ProfileSettingsActivity.EXTRA_NEW_PROXY_LIST)) 0L else DataStore.selectedGroupForImport()
                    return@withContext createEntity().applyDefaultValues().also { it.init() }
                }
                val entity = proxyEntity
                if (entity == null || !entity.canBuild()) {
                    onMainDispatcher {
                        if (entity != null) {
                            Toast.makeText(
                                this@ProfileEditorActivity,
                                if (entity.isHysteria1()) R.string.hysteria1_retired else R.string.profile_unsupported,
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        finish()
                    }
                    return@withContext null
                }
                // Another kind of profile may have taken the id, as a restore can put one there while this editor was gone.
                val stored = entity.requireBean()
                if (stored.javaClass != createEntity().javaClass) {
                    onMainDispatcher {
                        Toast.makeText(this@ProfileEditorActivity, R.string.profile_editor_conflict, Toast.LENGTH_LONG).show()
                        finish()
                    }
                    return@withContext null
                }
                DataStore.editingGroup = entity.groupId
                readMoveTargets(entity)
                @Suppress("UNCHECKED_CAST")
                (stored as T).also { it.init() }
            } ?: return@launch
            loaded.original = bean.clone()
            val read = withContext(Dispatchers.Default) {
                val read = secrets.associateWith { DataStore.profileCacheStore.getString(it).orEmpty() } to keptKeys().associateWith(::stored)
                if (restore != null) {
                    val draft = restore.getBundle(DRAFT)!!
                    for (key in draft.keySet()) {
                        @Suppress("DEPRECATION")
                        when (val value = draft.get(key)) {
                            is String -> put(key, value)
                            is Boolean -> put(key, value)
                        }
                    }
                    restored()
                }
                read
            }
            loaded.secrets = read.first
            loaded.values = read.second
            DataStore.dirty = restore?.getBoolean(DIRTY) ?: false
            restore?.let { dropped.addAll(it.getStringArrayList(PENDING).orEmpty() + it.getStringArrayList(EDITED_SECRETS).orEmpty()) }
            more = restore?.getBoolean(MORE) ?: sections().any { (_, _, extra) -> extra.any(::used) }
            restoring = null
            storedShown = editingId != 0L
            start()
        }
    }

    private fun start() {
        DataStore.profileCacheStore.registerChangeListener(this)
        onReady()
        if (isFinishing) return
        ready = true
        val queued = waiting.toList()
        waiting.clear()
        queued.forEach { it() }
    }

    /** Runs [action] once the draft is on screen. */
    protected fun whenReady(action: () -> Unit) {
        if (ready) action() else waiting += action
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        restoring?.let {
            outState.putAll(it)
            return
        }
        if (!ready) return
        outState.putString(DRAFT_STORE, DataStore.profileCacheStoreId)
        val store = DataStore.profileCacheStore
        // Only what the form changed: the rest is read again from the profile, which may have changed meanwhile.
        // A value too large for the saved state is lost as a secret is.
        val lost = ArrayList(secrets.filter { store.getString(it).orEmpty() != loaded.secrets[it] })
        outState.putBundle(
            DRAFT,
            Bundle().apply {
                for (key in keptKeys()) {
                    when (val value = stored(key)) {
                        loaded.values[key] -> {}
                        is String -> if (value.length > LARGEST_KEPT) lost += key else putString(key, value)
                        is Boolean -> putBoolean(key, value)
                    }
                }
            },
        )
        // Custom JSON can hold passwords: edited, or open in its editor, it is lost too.
        lost += loaded.customJson.keys + listOfNotNull(customJsonKey)
        customJsonKey?.let { outState.putString(CUSTOM_JSON, it) }
        outState.putBoolean(DIRTY, DataStore.dirty)
        outState.putBoolean(MORE, more)
        outState.putStringArrayList(PENDING, ArrayList(dropped))
        outState.putStringArrayList(EDITED_SECRETS, ArrayList(lost.distinct()))
    }

    // The draft's keys kept in the saved state: the schema's values and [draftKeys], not the secrets.
    private fun keptKeys() = items.mapNotNull { it.key.takeIf { _ -> it.kind in VALUES } } + draftKeys - secrets

    private fun stored(key: String): Any? = DataStore.profileCacheStore.let { it.getString(key) ?: it.getBoolean(key) }

    override fun onDestroy() {
        DataStore.profileCacheStore.unregisterChangeListener(this)
        super.onDestroy()
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key != Key.PROFILE_DIRTY) {
            DataStore.dirty = true
            dropped.remove(key)
        }
        revision++
    }

    // Where the profile can move: the other basic groups, when it sits in one.
    private fun readMoveTargets(entity: ProxyEntity) {
        val groups = ProfileDatabase.groupDao.allGroups()
        moveTargets = groups.filter { it.type == GroupType.BASIC && it.id != entity.groupId }
        canMove = groups.firstOrNull { it.id == entity.groupId }?.type == GroupType.BASIC && moveTargets.isNotEmpty()
    }

    /** The error under the field [key] holding [value], or null. */
    private fun error(key: String, value: String): String? {
        if (key in dropped) return getString(R.string.profile_editor_secret_again)
        numbers[key]?.let { range ->
            if (value.isNotEmpty() && value.toIntOrNull()?.takeIf { it in range } == null) {
                return if (range == WHOLE_NUMBER) getString(R.string.profile_editor_number) else getString(R.string.wireguard_number_out_of_range, range.first, range.last)
            }
        }
        return problem(key, value)
    }

    /** The error under a field the editor draws itself ([drawField]), or null. */
    protected fun errorOf(key: String): String? = error(key, text(key))

    private fun hasErrors() = dropped.any(::shown) || items.any { item -> item.kind == SettingKind.TEXT && item.key?.let { shown(it) && error(it, text(it)) != null } == true }

    /** Whether the form may not be stored as it is; then a message says why. */
    protected fun formErrors(): Boolean {
        val errors = hasErrors()
        // An error under a folded field shows once More options opens.
        if (errors) more = true
        val problem = if (errors) getString(R.string.profile_editor_fix_errors) else draftProblem()
        problem?.let { snackbar(it).show() }
        return problem != null
    }

    /** Checks the form and stores it; nothing happens while a field shows an error. */
    fun save() = whenReady {
        if (saving || formErrors()) return@whenReady
        saving = true
        runOnDefaultDispatcher {
            try {
                saveAndExit()
            } finally {
                onMainDispatcher { saving = false }
            }
        }
    }

    open suspend fun saveAndExit() = store(DataStore.editingId, DataStore.editingGroup) { serialize() }

    /**
     * Stores the form and closes: [fill] writes the edited settings into a bean, which for a stored profile is merged into
     * the row as it is now, only what the form changed; [editingId] (0 for a new profile) and [editingGroup] say where.
     */
    protected suspend fun store(editingId: Long, editingGroup: Long, fill: T.() -> Unit) {
        if (editingId == 0L) {
            val group = editingGroup.takeIf { it > 0L }
                ?: GroupManager.createGroup(ProxyGroup(name = intent.getStringExtra(ProfileSettingsActivity.EXTRA_NEW_PROXY_LIST), type = GroupType.PROXIES)).id
            ProfileManager.createProfile(group, createEntity().apply(fill))
        } else {
            val stored = proxyEntity ?: return onMainDispatcher { finish() }
            val original = loaded.original ?: return

            // The bean as read, with the custom JSON edited meanwhile, takes the form.
            @Suppress("UNCHECKED_CAST")
            val edited = (stored.requireBean().clone() as T).apply {
                loaded.customJson[Key.SERVER_CUSTOM]?.let { customConfigJson = it }
                loaded.customJson[Key.SERVER_CUSTOM_OUTBOUND]?.let { customOutboundJson = it }
            }.apply(fill)

            @Suppress("UNCHECKED_CAST")
            val saved = ProfileManager.updateChangedFields(stored.id, original, edited) { mergedProblem(it as T) == null }
                ?: return onMainDispatcher { snackbar(R.string.profile_editor_conflict).show() }
            if (stored.id == DataStore.selectedProxy) NekoBox.stopService()
            // Where it left from was measured with the old settings.
            DataStore.forgetProxyExits(listOf(stored.id))
            ProfileManager.postUpdate(saved)
        }
        onMainDispatcher { finish() }
    }

    /** The bean the form would store now: the profile as read, with the form's settings. For tests. */
    internal fun edited(): T {
        @Suppress("UNCHECKED_CAST")
        return ((loaded.original ?: createEntity().applyDefaultValues()).clone() as T).apply { serialize() }
    }

    private fun askToSave() = ProfileEditorUnsavedDialog().apply { key() }.show(supportFragmentManager, null)

    private fun confirmDelete() {
        if (DataStore.editingId == 0L) return finish()
        ProfileEditorDeleteDialog().apply {
            arg(ProfileIdArg(DataStore.editingId, DataStore.editingGroup, tailscaleTarget))
            key()
        }.show(supportFragmentManager, null)
    }

    /** Deletes the profile once its removal is confirmed. */
    open fun deleteConfirmed(target: ProfileIdArg) {
        runOnDefaultDispatcher { ProfileManager.deleteProfile(target.groupId, target.profileId) }
        finish()
    }

    // Custom JSON goes into the stored bean as read, which Save writes from.
    private var customJsonKey: String? = null
    private val editCustomJson = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val key = customJsonKey ?: return@registerForActivityResult
        customJsonKey = null
        // Only a JSON saved in its editor counts, which also clears a lost one's mark.
        if (key in dropped) return@registerForActivityResult
        val value = DataStore.profileCacheStore.getString(key).orEmpty()
        if (value != customJsonOf(key)) loaded.customJson[key] = value
    }

    // The custom JSON [key] as the form has it: saved in its editor, else as read.
    private fun customJsonOf(key: String, bean: AbstractBean? = proxyEntity?.requireBean()) = loaded.customJson[key] ?: (if (key == Key.SERVER_CUSTOM) bean?.customConfigJson else bean?.customOutboundJson).orEmpty()

    internal fun openCustomJson(key: String) = whenReady {
        val bean = proxyEntity?.requireBean() ?: return@whenReady
        val lost = key in dropped
        DataStore.profileCacheStore.putString(key, customJsonOf(key, bean))
        // Seeding its editor is no edit: a lost JSON stays marked until one is saved there.
        if (lost) dropped += key
        customJsonKey = key
        editCustomJson.launch(Intent(this, ConfigEditActivity::class.java).putExtra("key", key))
    }

    private fun createShortcut() {
        val entity = proxyEntity ?: return
        val shortcut = ShortcutInfoCompat.Builder(this, "shortcut-profile-${entity.id}")
            .setShortLabel(entity.displayName())
            .setLongLabel(entity.displayName())
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_qu_shadowsocks_launcher))
            .setIntent(Intent(this, QuickToggleShortcut::class.java).setAction(Intent.ACTION_MAIN).putExtra("profile", entity.id))
            .build()
        ShortcutManagerCompat.requestPinShortcut(this, shortcut, null)
    }

    private fun move() {
        val entity = proxyEntity ?: return
        val groups = moveTargets.takeIf { it.isNotEmpty() } ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.move)
            .setItems(groups.map { it.displayName() }.toTypedArray()) { _, which ->
                val group = groups[which]
                runOnDefaultDispatcher {
                    val oldGroupId = entity.groupId
                    entity.groupId = group.id
                    // Only the group is stored: the editor's copy of the row is as old as the editor.
                    ProfileDatabase.proxyDao.updateGroup(entity.id, group.id)
                    ProfileManager.postUpdate(entity)
                    GroupManager.postUpdate(oldGroupId)
                    GroupManager.postUpdate(group.id)
                    DataStore.editingGroup = group.id
                    runOnMainDispatcher { finish() }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Whether the profile Delete and the menu act on is read: at once for a new one, which Delete drops. */
    val profileRead get() = DataStore.editingId == 0L || storedShown

    @Composable
    private fun Screen() {
        EditorForm(
            stringResource(editorTitle),
            onBackPressedDispatcher::onBackPressed,
            R.drawable.ic_close,
            stringResource(R.string.close),
            null,
            actions = { glass -> Actions(glass) },
        ) { if (ready) Form() }
    }

    @Composable
    private fun RowScope.Actions(glass: GlassHost?) {
        if (saving) return
        if (profileRead && !busy) BarButton(R.drawable.ic_delete, stringResource(R.string.delete), ::confirmDelete, glass = glass)
        if (ready) BarButton(R.drawable.ic_check, stringResource(R.string.apply), ::save, glass = glass)
        val shortcut = offersCustomJson && Build.VERSION.SDK_INT >= 26
        if (!storedShown || !(shortcut || canMove || offersCustomJson)) return
        var open by remember { mutableStateOf(false) }
        Box {
            BarButton(R.drawable.ic_more_vert, stringResource(R.string.more_options), { open = true }, glass = glass)
            DropdownMenu(open, { open = false }) {
                val close = { open = false }
                if (shortcut) MenuItem(R.string.create_shortcut, close, ::createShortcut)
                if (canMove) MenuItem(R.string.move, close, ::move)
                if (offersCustomJson) {
                    MenuItem(R.string.custom_outbound_json, close) { openCustomJson(Key.SERVER_CUSTOM_OUTBOUND) }
                    MenuItem(R.string.custom_config_json, close) { openCustomJson(Key.SERVER_CUSTOM) }
                }
            }
        }
    }

    @Composable
    private fun MenuItem(text: Int, close: () -> Unit, action: () -> Unit) = DropdownMenuItem({ Text(stringResource(text)) }, {
        close()
        action()
    })

    // The schema's fields by category: the category, the fields that show, and those folded under More options.
    private fun sections(): List<Triple<SettingItem?, List<SettingItem>, List<SettingItem>>> {
        val sections = mutableListOf<Pair<SettingItem?, MutableList<SettingItem>>>(null to mutableListOf())
        for (item in items) if (item.kind == SettingKind.CATEGORY) sections += item to mutableListOf() else sections.last().second += item
        return sections.map { (category, fields) ->
            val all = category?.key in folded
            val (extra, main) = fields.partition { all || it.key in folded }
            Triple(category, main, extra)
        }
    }

    // A folded field is in use when it holds something other than its default.
    private fun used(item: SettingItem): Boolean {
        val key = item.key ?: return false
        return when (item.kind) {
            SettingKind.SWITCH -> flag(key) != (item.default == "true")
            SettingKind.TEXT, SettingKind.CHOICE -> text(key).let { it.isNotBlank() && it != item.default && !(key in numbers && it == "0") }
            else -> false
        }
    }

    @Composable
    private fun Form() {
        watch()
        val sections = remember { sections() }
        for ((category, main, _) in sections) {
            if (category != null && main.any { it.key == null || shown(it.key) }) EditorSection(category.title)
            main.forEach { key(it.key ?: it.title) { Item(it) } }
        }
        if (sections.any { it.third.isNotEmpty() }) {
            MoreOptions(more, { more = it }, stringResource(R.string.route_editor_more), stringResource(R.string.route_editor_fewer)) {
                for ((category, _, extra) in sections) {
                    if (category != null && extra.any { it.key == null || shown(it.key) }) EditorSection(category.title)
                    extra.forEach { key(it.key ?: it.title) { Item(it) } }
                }
            }
        }
        Footer()
        for ((key, title) in listOf(Key.SERVER_CUSTOM_OUTBOUND to R.string.custom_outbound_json, Key.SERVER_CUSTOM to R.string.custom_config_json)) {
            if (key in dropped) {
                Text(
                    stringResource(title) + ": " + stringResource(R.string.profile_editor_secret_again),
                    Modifier.fillMaxWidth().padding(top = 12.dp).testTag(key),
                    MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }

    @Composable
    private fun Item(item: SettingItem) {
        val key = item.key
        if (key != null && !shown(key)) return
        if (drawField(item)) return
        when (item.kind) {
            SettingKind.TEXT -> TextItem(item, key!!)

            SettingKind.SWITCH -> {
                EditorSwitch(item.title, flag(key!!), { put(key, it) }, Modifier.testTag(key), enabled = !saving)
                item.summary?.let { EditorNote(it) }
            }

            SettingKind.CHOICE -> ChoiceItem(item, key!!)

            else -> EditorRow(item.title, item.summary.orEmpty(), null, Modifier.padding(top = 8.dp))
        }
    }

    @Composable
    private fun TextItem(item: SettingItem, key: String) {
        val value = text(key)
        val helper = item.summary ?: item.dialogMessage
        val error = error(key, value)
        val number = key in numbers
        if (key !in secrets) {
            return EditorField(
                value,
                { put(key, it) },
                item.title,
                Modifier.testTag(key),
                helper = helper,
                error = error,
                lines = if (key in multiline) 3 else 1,
                keyboardType = if (number) KeyboardType.Number else KeyboardType.Text,
                readOnly = !item.enabled,
                enabled = !saving,
            )
        }
        SecretField(value, { put(key, it) }, item.title, key, helper, error, key in multiline, key !in concealed, enabled = !saving)
    }

    @Composable
    private fun ChoiceItem(item: SettingItem, key: String) {
        val value = text(key)
        val index = item.values.indexOf(value)
        if (item.entries.size <= CHIPS) {
            Text(item.title, Modifier.fillMaxWidth().padding(top = 16.dp), style = MaterialTheme.typography.titleMedium)
            EditorChips(item.entries, { it == index }, { put(key, item.values[it]) }, Modifier.testTag(key), enabled = !saving)
        } else {
            EditorRow(
                item.title,
                item.entries.getOrNull(index) ?: value,
                { showChoiceDialog(this, item.title, item.entries.map { it to null }, index) { put(key, item.values[it]) } }.takeUnless { saving },
                Modifier.padding(top = 8.dp).testTag(key),
            )
        }
    }

    companion object {
        /** A whole number from 0 up: main's number fields took digits only. */
        val WHOLE_NUMBER = 0..Int.MAX_VALUE
        val PORT = 0..65535

        /** The saved state's key of the draft store's id, which a new process does not have. */
        const val DRAFT_STORE = "draftStore"
        private const val DRAFT = "draft"
        private const val DIRTY = "dirty"
        private const val MORE = "more"
        private const val PENDING = "secretsToEnter"
        private const val EDITED_SECRETS = "secretsEdited"
        private const val CUSTOM_JSON = "customJsonKey"

        // Characters of one value the saved state keeps, about 64 KiB.
        private const val LARGEST_KEPT = 32 * 1024
        private const val CHIPS = 4
        private val VALUES = setOf(SettingKind.TEXT, SettingKind.SWITCH, SettingKind.CHOICE, SettingKind.CONFIG)
    }
}

/**
 * A password or key of the form, masked, with [revealable] a button at its end that shows it. A masked field offers no
 * copy or cut, and the keyboard learns nothing from it.
 */
@Composable
fun SecretField(value: String, onChange: (String) -> Unit, label: String, tag: String, helper: String?, error: String?, multiline: Boolean, revealable: Boolean, enabled: Boolean = true) {
    var shown by rememberSaveable(tag) { mutableStateOf(false) }
    OutlinedTextField(
        value,
        onChange,
        Modifier.fillMaxWidth().padding(top = 12.dp).testTag(tag),
        enabled = enabled,
        label = { Text(label) },
        trailingIcon = if (revealable) {
            {
                IconButton({ shown = !shown }) {
                    Icon(
                        painterResource(if (shown) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                        stringResource(if (shown) R.string.profile_editor_hide else R.string.profile_editor_show, label),
                    )
                }
            }
        } else {
            null
        },
        supportingText = (error ?: helper)?.let { { Text(it) } },
        isError = error != null,
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        singleLine = !multiline,
        minLines = if (multiline) 3 else 1,
        // Shown or not, the keyboard learns nothing from it.
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
    )
}

/** What the editor read when it filled its draft, kept across a recreation in this process: never in the saved state. */
class LoadedProfile : ViewModel() {
    /** The profile as read, which Save compares the form with. */
    var original: AbstractBean? = null

    /** The secrets as read, to tell which the form changed. */
    var secrets: Map<String, String> = emptyMap()

    /** The other values of the draft as read, to tell which the form changed. */
    var values: Map<String, Any?> = emptyMap()

    /** Custom JSON saved in its editor, by its draft key, until the profile is saved. */
    val customJson = HashMap<String, String>()
}

class ProfileEditorUnsavedDialog : AlertDialogFragment<Empty, Empty>() {
    override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
        setTitle(R.string.unsaved_changes_prompt)
        // Tapped in a dialog restored before the draft is back, Yes waits for it.
        setPositiveButton(R.string.yes) { _, _ -> (requireActivity() as ProfileEditorActivity<*>).save() }
        setNegativeButton(R.string.no) { _, _ -> requireActivity().finish() }
        setNeutralButton(android.R.string.cancel, null)
    }
}

class ProfileEditorDeleteDialog : AlertDialogFragment<ProfileIdArg, Empty>() {
    override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
        setTitle(R.string.delete_confirm_prompt)
        setPositiveButton(R.string.yes) { _, _ -> (requireActivity() as ProfileEditorActivity<*>).deleteConfirmed(arg) }
        setNegativeButton(R.string.no, null)
    }
}
