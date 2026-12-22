package xyz.nekobyte.nekobox.ui.compose

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.XmlRes
import androidx.appcompat.app.AlertDialog
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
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
import xyz.nekobyte.nekobox.dns.DnsSettings
import xyz.nekobyte.nekobox.fmt.AbstractBean
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.applyDefaultValues
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher
import xyz.nekobyte.nekobox.ktx.runOnMainDispatcher
import xyz.nekobyte.nekobox.ktx.showAllowingStateLoss
import xyz.nekobyte.nekobox.ui.AlertDialogFragment
import xyz.nekobyte.nekobox.ui.Empty
import xyz.nekobyte.nekobox.ui.SettingItem
import xyz.nekobyte.nekobox.ui.SettingKind
import xyz.nekobyte.nekobox.ui.ThemedActivity
import xyz.nekobyte.nekobox.ui.profile.ConfigEditActivity
import xyz.nekobyte.nekobox.ui.profile.TextMateSetup
import xyz.nekobyte.nekobox.ui.readSettingsSchema
import xyz.nekobyte.nekobox.ui.setComposeContent
import java.util.UUID
import java.util.concurrent.Callable
import kotlin.reflect.KMutableProperty1

/** What the text of a [ProfileField] must be for the profile to be saved. */
enum class FieldKind {
    TEXT,

    /** A whole number; empty stores 0. */
    NUMBER,

    /** A port, 1 to 65535. */
    PORT,

    /** Up to five digits, no sign; anything else typed is dropped. */
    DIGITS,

    /** A whole number from 0, digits only, of any length an Int holds; anything else typed is dropped. */
    UNSIGNED,
}

/**
 * One setting of a profile, under [key], the key of its row in the editor's schema file (res/xml/\*_preferences.xml):
 * [read] gives the bean's value as the form holds it, text ("true" or "false" for a switch); [write] stores the form's
 * text into a bean. A [secret] is masked and never goes into saved state. [lines] above 1 gives a box that grows.
 */
class ProfileField<in B : AbstractBean>(
    val key: String,
    val read: (B) -> String,
    val write: (B, String) -> Unit,
    val kind: FieldKind = FieldKind.TEXT,
    val secret: Boolean = false,
    val lines: Int = 1,
    /** A secret that is never shown, not even on request. */
    val concealed: Boolean = false,
) {
    fun valid(text: String) = when (kind) {
        FieldKind.TEXT -> true
        FieldKind.NUMBER -> text.isBlank() || text.trim().toIntOrNull() != null
        FieldKind.PORT -> text.trim().toIntOrNull() in 1..65535
        FieldKind.DIGITS -> text.isBlank() || text.trim().matches(Regex("\\d{1,5}"))
        FieldKind.UNSIGNED -> text.isBlank() || (text.trim().all(Char::isDigit) && text.trim().toIntOrNull() != null)
    }

    /** [text] as typed, kept to what the field takes. */
    fun typed(text: String) = when (kind) {
        FieldKind.DIGITS -> text.filter(Char::isDigit).take(5)
        FieldKind.UNSIGNED -> text.filter(Char::isDigit)
        else -> text
    }

    /** Whether [a] and [b] store the same: a number typed with a leading zero is the number. */
    fun same(a: String?, b: String?): Boolean {
        if (a == b) return true
        if (kind == FieldKind.TEXT || a == null || b == null) return false
        val number = a.trim().toIntOrNull()
        return number != null && number == b.trim().toIntOrNull()
    }
}

fun <B : AbstractBean> textField(key: String, property: KMutableProperty1<B, String?>, secret: Boolean = false, lines: Int = 1, concealed: Boolean = false) = ProfileField<B>(key, { property.get(it).orEmpty() }, { bean, text -> property.set(bean, text) }, secret = secret || concealed, lines = lines, concealed = concealed)

/** A number field; left empty, it stores [blank] (a field's default where the profile has one). */
fun <B : AbstractBean> numberField(key: String, property: KMutableProperty1<B, Int?>, kind: FieldKind = FieldKind.NUMBER, blank: Int = 0) = ProfileField<B>(key, { property.get(it)?.toString().orEmpty() }, { bean, text -> property.set(bean, text.trim().toIntOrNull() ?: blank) }, kind)

fun <B : AbstractBean> switchField(key: String, property: KMutableProperty1<B, Boolean?>) = ProfileField<B>(key, { (property.get(it) == true).toString() }, { bean, text -> property.set(bean, text.toBoolean()) })

/** The name, address and port every profile has; its schema names the name [nameKey]. */
fun serverFields(nameKey: String): List<ProfileField<AbstractBean>> = listOf(
    textField(nameKey, AbstractBean::name),
    textField(Key.SERVER_ADDRESS, AbstractBean::serverAddress),
    numberField(Key.SERVER_PORT, AbstractBean::serverPort, FieldKind.PORT),
)

/**
 * A profile editor in the house editor form, every field inline, in the order and with the labels of its schema file;
 * the categories after the first (or [foldedCategories]) fold under More options, open when the profile uses any of
 * them. The form edits a draft of text values; nothing is stored until Save, which writes only the fields changed here
 * over the profile as stored now, in one transaction, or says that one of them was changed elsewhere too. Leaving with
 * changes asks first. The draft survives the screen being rebuilt, also in a new process, but for its secrets, which
 * are kept in memory only: in a new process they are the stored profile's again, and one that was changed asks to be
 * entered again.
 */
abstract class ProfileEditorActivity<B : AbstractBean>(@XmlRes private val schemaFile: Int) : ThemedActivity() {

    /** A new profile of this editor's kind, before its defaults. */
    abstract fun createBean(): B

    /** The fields of [bean], the stored profile or a new one, by their schema keys. */
    abstract fun fields(bean: B): List<ProfileField<B>>

    /** Whether the row [key] shows while the form holds [values]. */
    open fun shows(key: String, values: Map<String, String>) = true

    /** The label of the row [key] in place of its schema title, or null. */
    open fun label(key: String, values: Map<String, String>): String? = null

    /** The choices of the row [key], names and values, in place of its schema entries, or null. */
    open fun choices(key: String, values: Map<String, String>): List<Pair<String, String>>? = null

    /** [values] after an edit, with what depends on the edited field brought in line. */
    open fun adjust(values: Map<String, String>) = values

    /**
     * [changes] over [base], with what [adjust] changes because of them: a field it would change in [base] alone (a
     * profile stored that way, such as an imported Snell v2 with UDP) keeps its value.
     */
    private fun adjusted(base: Map<String, String>, changes: Map<String, String>): Map<String, String> {
        val alone = adjust(base)
        val with = adjust(base + changes)
        return (base + changes).mapValues { (key, value) -> if (key in changes || with[key] != alone[key]) with.getValue(key) else value }
    }

    /** The keys of the categories that fold under More options; null folds every category after the first. */
    open val foldedCategories: Set<String>? get() = null

    /** What kind of profile [bean] is, for this editor: a stored profile of another kind is not edited here. */
    open fun kindOf(bean: AbstractBean): String = bean.javaClass.name

    /** The bar's title. */
    open val editorTitle: Int get() = R.string.profile_config

    /** Whether the menu offers the profile's custom JSON and a shortcut that connects it. */
    open val offersCustomJson: Boolean get() = true

    /** What is wrong with the row [key] while the form holds [values], shown under it; null when nothing is. */
    open fun problem(key: String, values: Map<String, String>): String? = null

    /** What keeps [bean], the form's profile or the form merged into the stored one, from being saved; null for nothing. */
    open fun beanProblem(bean: B): String? = null

    /** The rows of the schema this editor draws itself ([CustomRow]), by key. */
    open val customRows: Set<String> get() = emptySet()

    /** Draws the row [item] of [customRows] while the form holds [values]. */
    @Composable
    internal open fun CustomRow(item: SettingItem, values: Map<String, String>) {}

    /** What the form shows after the schema's rows. */
    @Composable
    open fun Footer(values: Map<String, String>) {}

    /** The profile is read, [bean] stored or new; on the main thread, before its draft shows. */
    open fun loaded(bean: B) {}

    /**
     * The profile was saved: [changed] when the save wrote something, [followUp] what the editor asked of that save
     * ([save]); on the main thread, before the editor closes. Both come with the save, also to a screen rebuilt meanwhile.
     */
    open fun saved(changed: Boolean, followUp: String?) {}

    /** The Tailscale node this editor loaded, as it was then; null for any other profile. Delete removes only it. */
    open val tailscaleTarget: TailscaleTarget? get() = null

    /** Deletes the profile once its removal is confirmed. */
    open fun deleteConfirmed(target: ProfileIdArg) {
        runOnDefaultDispatcher { ProfileManager.deleteProfile(target.groupId, target.profileId) }
        finish()
    }

    /** Whether an action on the stored profile is under way, which then offers no Delete. */
    protected var busy by mutableStateOf(false)

    /** Whether the row [key] takes edits while the form holds [values]; one that does not still shows its value. */
    open fun editable(key: String, values: Map<String, String>) = true

    /** Whether a save is under way: rows and actions the editor draws take nothing meanwhile. */
    val saveRunning get() = saving

    /** Whether the draft's [key] differs from the profile as read. */
    fun edited(key: String) = draft?.get(key) != original[key]

    /**
     * Runs [action] on this editor once its draft is loaded: at once when it is, else queued. The queue outlives a rebuild
     * of the screen (in memory, never in the saved state) and is run in order, right as the draft shows: a child's answer,
     * a refresh, Back and Save each act on the loaded draft, in the order they came. [action] gets the editor it runs on,
     * which may be a rebuilt one.
     */
    @Suppress("UNCHECKED_CAST")
    fun <A : ProfileEditorActivity<*>> A.afterLoad(action: A.() -> Unit) {
        if (draft != null && holds == 0) return action()
        pending.actions += { editor -> (editor as A).action() }
    }

    /**
     * Runs [lookup] once the draft is loaded, and holds the queue ([afterLoad]) until it ends: what came meanwhile (a
     * child's answer, Back, Save) then acts on the draft as the lookup left it. A rebuild cuts the lookup off; the rebuilt
     * editor starts its own from [loaded].
     */
    fun <A : ProfileEditorActivity<*>> A.holdingQueue(lookup: suspend A.() -> Unit) = afterLoad {
        holds++
        lifecycleScope.launch {
            try {
                lookup()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
            }
            holds--
            drain()
        }
    }

    // What waits for the draft, in order; and the lookups that hold it back.
    private val pending by viewModels<PendingActions>()
    private var holds = 0

    private fun drain() {
        while (draft != null && holds == 0 && !isFinishing) {
            val next = pending.actions.removeFirstOrNull() ?: return
            next(this)
        }
    }

    /** The stored profile being edited; 0 for a new one. */
    protected val editingId by lazy { intent.getLongExtra(EXTRA_PROFILE_ID, 0L) }
    private val schema by lazy { readSettingsSchema(this, schemaFile) }

    // The group a new profile goes to; 0 for a first list of proxies, made on Save.
    private var targetGroup = 0L
    private var boundFields: List<ProfileField<B>> = emptyList()
    private var loaded: B? = null
    private var original: Map<String, String> = emptyMap()
    private var draft by mutableStateOf<Map<String, String>?>(null)
    private var shownSentence by mutableStateOf<String?>(null)
    private var more by mutableStateOf(false)

    // Secrets changed before the process ended, which were not kept: each asks to be entered again until edited.
    private var notKept by mutableStateOf(emptySet<String>())

    // The stored profile once read, for the actions on it; null for a new one.
    private var stored by mutableStateOf<ProxyEntity?>(null)
    private var moveTargets: List<ProxyGroup> = emptyList()

    // This open of the editor, under which its full draft, secrets included, is kept in memory across a recreation.
    private var openKey = ""

    // The saved state this screen was rebuilt from, until its draft is shown: rebuilt again before then, it passes it on.
    private var restoring: Bundle? = null

    // A change that was not kept counts as a change: leaving asks.
    private fun needSave() = draft.let { it != null && (it != original || notKept.isNotEmpty()) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (offersCustomJson) TextMateSetup.preload(this)
        onBackPressedDispatcher.addCallback(this) {
            afterLoad {
                if (needSave()) UnsavedChangesDialogFragment().apply { key() }.showAllowingStateLoss(supportFragmentManager) else finish()
            }
        }
        setComposeContent {
            NekoTheme {
                val shown = draft
                // The first sentence comes with the draft; from then on it follows a moment after typing stops.
                LaunchedEffect(shown) {
                    if (shown == null) return@LaunchedEffect
                    delay(WORDS)
                    shownSentence = withContext(Dispatchers.Default) { sentence(shown) }
                }
                EditorForm(
                    stringResource(editorTitle),
                    onBackPressedDispatcher::onBackPressed,
                    R.drawable.ic_close,
                    stringResource(R.string.close),
                    shownSentence?.let(::AnnotatedString),
                    actions = { glass ->
                        if (shown != null) {
                            // A profile not saved yet has nothing to delete; closing discards it. While a save runs,
                            // nothing else acts on the profile.
                            if (stored != null && !saving && !busy) BarButton(R.drawable.ic_delete, stringResource(R.string.delete), ::confirmDelete, glass = glass)
                            BarButton(R.drawable.ic_check, stringResource(R.string.apply), { afterLoad { save() } }, glass = glass)
                            stored?.takeIf { !saving }?.let { StoredMenu(it, glass) }
                        }
                    },
                    loaded = shown != null,
                ) { shown?.let { Form(it) } }
            }
        }

        val savedDraft = savedInstanceState?.getBundle(DRAFT)
        val savedOriginal = savedInstanceState?.getBundle(ORIGINAL)
        if (savedDraft != null && savedOriginal != null) {
            restoring = savedInstanceState
            openKey = savedInstanceState.getString(OPEN_KEY).orEmpty()
            more = savedInstanceState.getBoolean(MORE)
            targetGroup = savedInstanceState.getLong(GROUP)
            // Saving when the screen was rebuilt: this one closes when the save ends, or says why it did not.
            synchronized(saves) { saves[openKey] }?.let(::follow)
            val held = synchronized(heldDrafts) { heldDrafts[openKey] }
            val lost = savedInstanceState.getStringArrayList(LOST).orEmpty().toSet()
            load { read ->
                if (held != null) return@load Held(held.original, held.draft, held.notKept)
                // A new process: the state holds only what differed from the stored profile, without secrets or values too
                // large for it, which are the stored profile's again; those changed here ask to be entered again.
                val secrets = boundFields.filter { it.secret }.map { it.key }.toSet()
                fun restore(saved: Bundle) = read.mapValues { (key, value) -> if (key in secrets) value else saved.getString(key) ?: value }
                val restoredDraft = restore(savedDraft)
                val restoredOriginal = restore(savedOriginal)
                // Fields whose value as the editor opened is not in the state cannot tell a change made elsewhere since; a
                // change here that would change one of them as stored (by its setter or by what the serializer keeps)
                // is not taken on that unknown ground: it asks to be made again. A new profile has nothing stored to lose.
                val kept = savedDraft.keySet()
                val coupled = if (editingId == 0L) emptySet() else kept.filter { key -> restoredDraft[key] != read[key] && rewrites(key, restoredDraft.getValue(key), read, kept) }.toSet()
                Held(
                    restoredOriginal + coupled.associateWith { read.getValue(it) },
                    restoredDraft + coupled.associateWith { read.getValue(it) },
                    // Every bound field, also one no row shows (a Tailcat key pair), keeps its mark.
                    (lost intersect boundFields.map { it.key }.toSet()) + coupled,
                )
            }
            return
        }
        openKey = UUID.randomUUID().toString()
        load { read -> Held(read, read, emptySet()) }
    }

    private class Held(val original: Map<String, String>, val draft: Map<String, String>, val notKept: Set<String>)

    // Whether [value] written into field [key] of the loaded profile changes, as it would be stored, a field outside [kept].
    @Suppress("UNCHECKED_CAST")
    private fun rewrites(key: String, value: String, read: Map<String, String>, kept: Set<String>): Boolean {
        if (boundFields.firstOrNull { it.key == key }?.valid(value) != true) return false
        val written = stores(loaded!!.clone() as B, read, mapOf(key to value), boundFields)
        return boundFields.any { it.key != key && it.key !in kept && !it.same(written[it.key], read[it.key]) }
    }

    /**
     * What a save stores: [local], this editor's changes by field key, over [base], the values [bean] holds, with what
     * depends on them brought in line ([adjust]), written into [bean] and read back as stored (serialized and read again:
     * what a setter or the serializer drops is gone). Changes [bean]; the values read back.
     */
    @Suppress("UNCHECKED_CAST")
    private fun stores(bean: B, base: Map<String, String>, local: Map<String, String>, fields: List<ProfileField<B>>): Map<String, String> {
        val target = adjusted(base, local)
        for (field in fields) target[field.key]?.takeIf { it != base[field.key] && field.valid(it) }?.let { field.write(bean, it) }
        val stored = bean.clone() as B
        return fields.associate { it.key to it.read(stored) }
    }

    // The profile as this editor opened it: the loaded one with the values it had then (saved state's, after a new process).
    @Suppress("UNCHECKED_CAST")
    private fun baseline(original: Map<String, String>, fields: List<ProfileField<B>>) = (loaded!!.clone() as B).also { bean ->
        for (field in fields) original[field.key]?.takeIf { !field.same(field.read(bean), it) && field.valid(it) }?.let { field.write(bean, it) }
    }

    // Reads the profile, or makes a new one, and shows the draft [start] makes of its values.
    @Suppress("UNCHECKED_CAST")
    private fun load(start: (Map<String, String>) -> Held) = lifecycleScope.launch {
        loadGate?.invoke()
        val restored = restoring != null
        val entity = withContext(Dispatchers.IO) {
            if (editingId == 0L) {
                if (!restored) {
                    targetGroup = intent.getLongExtra(EXTRA_GROUP_ID, 0L).takeIf { it > 0L }
                        ?: if (intent.hasExtra(EXTRA_NEW_PROXY_LIST)) 0L else DataStore.selectedGroupForImport()
                }
                return@withContext null
            }
            ProfileDatabase.proxyDao.getById(editingId)?.also { entity ->
                val groups = ProfileDatabase.groupDao.allGroups()
                // Where it can move: the other basic groups, when it sits in one.
                moveTargets = if (groups.firstOrNull { it.id == entity.groupId }?.type == GroupType.BASIC) {
                    groups.filter { it.type == GroupType.BASIC && it.id != entity.groupId }
                } else {
                    emptyList()
                }
            }
        }
        if (editingId != 0L && (entity == null || !entity.canBuild())) {
            if (entity != null) {
                Toast.makeText(this@ProfileEditorActivity, if (entity.isHysteria1()) R.string.hysteria1_retired else R.string.profile_unsupported, Toast.LENGTH_LONG).show()
            }
            finish()
            return@launch
        }
        // A restore can put another kind of profile under the id: this editor neither reads nor saves it.
        val storedBean = entity?.requireBean()
        val expected = restoring?.getString(KIND)
        val otherKind = storedBean != null && (!createBean().javaClass.isInstance(storedBean) || (expected != null && expected != kindOf(storedBean)))
        if (otherKind) {
            Toast.makeText(this@ProfileEditorActivity, R.string.profile_editor_replaced, Toast.LENGTH_LONG).show()
            finish()
            return@launch
        }
        val bean = storedBean as B? ?: createBean().applyDefaultValues()
        // Home opens the group the edited profile is in.
        DataStore.editingGroup = entity?.groupId ?: targetGroup
        boundFields = fields(bean) + customFields
        loaded = bean
        // A new profile shows the schema's defaults its bean leaves unset, as unchanged.
        fun read(of: B) = boundFields.associate { it.key to it.read(of) }.let { values -> if (entity == null) withSchemaDefaults(values) else values }
        val held = start(read(bean))
        if (!restored) {
            val defaults = read(createBean().applyDefaultValues())
            val folded = folded()
            more = boundFields.any { it.key in folded && defaults[it.key] != held.draft[it.key] }
        }
        restoring = null
        original = held.original
        notKept = held.notKept
        this@ProfileEditorActivity.stored = entity
        loaded(bean)
        if (isFinishing) return@launch
        shownSentence = sentence(held.draft)
        draft = held.draft
        drain()
    }

    private fun withSchemaDefaults(values: Map<String, String>) = values + schema.mapNotNull { item ->
        val key = item.key ?: return@mapNotNull null
        item.default?.takeIf { it.isNotEmpty() && values[key] == "" }?.let { key to it }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val draft = draft
        if (draft == null) {
            // Rebuilt again before its draft showed: the state it was rebuilt from goes on.
            restoring?.let { saved ->
                outState.putString(OPEN_KEY, saved.getString(OPEN_KEY))
                outState.putBundle(DRAFT, saved.getBundle(DRAFT))
                outState.putBundle(ORIGINAL, saved.getBundle(ORIGINAL))
                outState.putStringArrayList(LOST, saved.getStringArrayList(LOST))
                outState.putBoolean(MORE, saved.getBoolean(MORE))
                outState.putLong(GROUP, saved.getLong(GROUP))
                outState.putString(KIND, saved.getString(KIND))
            }
            return
        }
        synchronized(heldDrafts) { heldDrafts[openKey] = Held(original, draft, notKept) }
        val secrets = boundFields.filter { it.secret }.map { it.key }.toSet()
        // Only what this editor changed; the rest is read again from storage.
        val changed = draft.keys.filter { draft[it] != original[it] }.toSet()
        // Secrets and values too large for saved state stay out of it: only their names go in.
        val lost = changed.filter { it in secrets || draft[it].orEmpty().length > MAX_SAVED_CHARS || original[it].orEmpty().length > MAX_SAVED_CHARS }.toSet()
        fun Map<String, String>.kept() = Bundle().also { bundle -> for (key in changed - lost) bundle.putString(key, get(key)) }
        outState.putString(OPEN_KEY, openKey)
        outState.putBundle(DRAFT, draft.kept())
        outState.putBundle(ORIGINAL, original.kept())
        outState.putStringArrayList(LOST, ArrayList(lost.filter { draft[it] != original[it] } + notKept))
        outState.putBoolean(MORE, more)
        outState.putLong(GROUP, targetGroup)
        outState.putString(KIND, loaded?.let(::kindOf))
    }

    override fun onDestroy() {
        if (isFinishing) {
            synchronized(heldDrafts) { heldDrafts.remove(openKey) }
            synchronized(saves) { saves.remove(openKey) }
        }
        super.onDestroy()
    }

    /** Whether the draft is on screen. */
    val ready get() = draft != null

    /** The stored profile as read; null for a new one or until read. */
    protected val storedProfile get() = stored

    /** Whether the profile Delete and the menu act on is read: at once for a new one. */
    val profileRead get() = editingId == 0L || stored != null

    /** The draft's value of [key]. */
    fun value(key: String) = draft?.get(key)

    /** Sets the draft's [key] to [value], as typed. */
    fun edit(key: String, value: String) {
        if (saving) return
        draft = draft?.let { adjusted(it, mapOf(key to value)) }
        notKept = notKept - key
    }

    /** Takes [value] as [key]'s stored value; the draft follows unless it was changed here. */
    protected fun refresh(key: String, value: String) {
        val draft = draft ?: return
        if (draft[key] == original[key]) this.draft = draft + (key to value)
        original = original + (key to value)
    }

    // The keys of the fields under More options.
    private fun folded(): Set<String> {
        val keys = mutableSetOf<String>()
        var category = -1
        var categoryKey: String? = null
        for (item in schema) {
            if (item.kind == SettingKind.CATEGORY) {
                category++
                categoryKey = item.key
                continue
            }
            val key = item.key ?: continue
            val folds = when (val named = foldedCategories) {
                null -> category >= 1
                else -> categoryKey != null && categoryKey in named
            }
            if (folds) keys += key
        }
        return keys
    }

    /** The sentence on top: the protocol, as the profile list names it, and the server; null for none. From any thread. */
    open fun sentence(values: Map<String, String>): String? {
        val preview = preview(values) ?: return null
        return getString(R.string.profile_editor_sentence, ProxyEntity().putBean(preview).displayType(), preview.displayAddress())
    }

    /** The profile as read with what [values] hold that can be saved. */
    @Suppress("UNCHECKED_CAST")
    protected fun preview(values: Map<String, String>): B? {
        val preview = (loaded ?: return null).clone() as B
        for (field in boundFields) values[field.key]?.takeIf(field::valid)?.let { field.write(preview, it) }
        return preview
    }

    private fun error(field: ProfileField<B>, values: Map<String, String>): String? = when {
        field.key in notKept -> getString(R.string.profile_editor_not_kept)
        !field.valid(values[field.key].orEmpty()) -> getString(if (field.kind == FieldKind.PORT) R.string.profile_editor_port_invalid else R.string.profile_editor_number_invalid)
        else -> problem(field.key, values)
    }

    /** The error under the row [key], drawn by the editor ([CustomRow]) or not, while the form holds [values]. */
    protected fun errorOf(key: String, values: Map<String, String>): String? = boundFields.firstOrNull { it.key == key }?.let { error(it, values) }

    @Composable
    private fun Form(values: Map<String, String>) {
        val folded = remember { folded() }
        Rows(values) { it !in folded }
        if (folded.isNotEmpty()) {
            MoreOptions(more, { more = it }, stringResource(R.string.route_editor_more), stringResource(R.string.route_editor_fewer)) {
                Rows(values) { it in folded }
            }
        }
        Footer(values)
    }

    // The schema's rows whose key [takes] and that show, each category's title over the first of its rows that does.
    @Composable
    private fun Rows(values: Map<String, String>, takes: (String) -> Boolean) {
        var dialog by rememberSaveable { mutableStateOf<String?>(null) }
        var heading: String? = null
        val byKey = boundFields.associateBy { it.key }
        for (item in schema) {
            if (item.kind == SettingKind.CATEGORY) {
                heading = item.title
                continue
            }
            val rowKey = item.key?.takeIf(takes) ?: continue
            if (!shows(rowKey, values)) continue
            if (rowKey in customRows) {
                heading?.let { EditorSection(it) }
                heading = null
                key(rowKey) { CustomRow(item, values) }
                continue
            }
            val field = byKey[rowKey] ?: continue
            heading?.let { EditorSection(it) }
            heading = null
            val title = label(rowKey, values) ?: item.title
            val value = values[rowKey].orEmpty()
            // Keyed by its field, so what a row remembers (a shown secret) stays with it as other rows come and go.
            key(rowKey) {
                when (item.kind) {
                    SettingKind.SWITCH -> {
                        EditorSwitch(title, value.toBoolean(), { edit(rowKey, it.toString()) }, Modifier.testTag(rowKey), enabled = !saving && editable(rowKey, values))
                        item.summary?.let { EditorNote(it) }
                        NotKept(rowKey)
                    }

                    SettingKind.CHOICE -> {
                        val options = choices(rowKey, values) ?: item.entries.zip(item.values)
                        val checked = options.indexOfFirst { it.second == value }
                        EditorRow(title, options.getOrNull(checked)?.first ?: value, { dialog = rowKey }.takeIf { !saving }, Modifier.testTag(rowKey))
                        if (dialog == rowKey) {
                            ChoiceDialog(title, options.map { ChoiceRow(it.first) }, checked, { dialog = null }) { edit(rowKey, options[it].second) }
                        }
                        NotKept(rowKey)
                    }

                    else -> EditorField(
                        value,
                        { edit(rowKey, field.typed(it)) },
                        title,
                        // Tagged by its schema key, for tests.
                        Modifier.testTag(rowKey),
                        helper = item.summary ?: item.dialogMessage,
                        error = error(field, values),
                        lines = field.lines,
                        keyboardType = if (field.kind == FieldKind.TEXT) KeyboardType.Text else KeyboardType.Number,
                        readOnly = !item.enabled,
                        enabled = !saving && editable(rowKey, values),
                        secret = field.secret,
                        revealable = !field.concealed,
                    )
                }
            }
        }
    }

    // Under a choice or a switch whose change was not kept: what a text field says as its error.
    @Composable
    private fun NotKept(key: String) {
        if (key in notKept) Text(stringResource(R.string.profile_editor_not_kept), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }

    // The actions on the stored profile, in the bar's menu.
    @Composable
    private fun StoredMenu(entity: ProxyEntity, glass: GlassHost?) {
        var open by remember { mutableStateOf(false) }
        Box {
            BarButton(R.drawable.ic_more_vert, stringResource(R.string.more_options), { open = true }, glass = glass)
            DropdownMenu(open, { open = false }) {
                listOfNotNull(
                    (R.string.create_shortcut to { createShortcut(entity) }).takeIf { offersCustomJson && Build.VERSION.SDK_INT >= 26 },
                    (R.string.move to { move(entity) }).takeIf { moveTargets.isNotEmpty() },
                    (R.string.custom_outbound_json to { editCustom(Key.SERVER_CUSTOM_OUTBOUND) }).takeIf { offersCustomJson },
                    (R.string.custom_config_json to { editCustom(Key.SERVER_CUSTOM) }).takeIf { offersCustomJson },
                ).forEach { (text, action) ->
                    DropdownMenuItem({ Text(stringResource(text)) }, {
                        open = false
                        action()
                    })
                }
            }
        }
    }

    private fun createShortcut(entity: ProxyEntity) {
        val shortcut = ShortcutInfoCompat.Builder(this, "shortcut-profile-${entity.id}")
            .setShortLabel(entity.displayName())
            .setLongLabel(entity.displayName())
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_qu_shadowsocks_launcher))
            .setIntent(
                Intent(this, QuickToggleShortcut::class.java).apply {
                    action = Intent.ACTION_MAIN
                    putExtra("profile", entity.id)
                },
            )
            .build()
        ShortcutManagerCompat.requestPinShortcut(this, shortcut, null)
    }

    // Only the group is stored, and the editor closes: its draft is left unsaved.
    private fun move(entity: ProxyEntity) {
        val groups = moveTargets
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.move)
            .setItems(groups.map { it.displayName() }.toTypedArray()) { _, which ->
                val group = groups[which]
                runOnDefaultDispatcher {
                    val oldGroupId = entity.groupId
                    entity.groupId = group.id
                    ProfileDatabase.proxyDao.updateGroup(entity.id, group.id)
                    ProfileManager.postUpdate(entity)
                    GroupManager.postUpdate(oldGroupId)
                    GroupManager.postUpdate(group.id)
                    // Home switches to the group the profile went to.
                    DataStore.editingGroup = group.id
                    runOnMainDispatcher { finish() }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // The code editor says RESULT_OK only once it has stored the text; left without saving, nothing comes back.
    private val editCustomConfig = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (it.resultCode == Activity.RESULT_OK) customEdited(Key.SERVER_CUSTOM) }
    private val editCustomOutbound = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (it.resultCode == Activity.RESULT_OK) customEdited(Key.SERVER_CUSTOM_OUTBOUND) }

    // The code editor edits the custom configuration [key] through the profile store; its text comes back into the draft.
    private fun editCustom(key: String) {
        DataStore.profileCacheStore.putString(key, draft?.get(key).orEmpty())
        (if (key == Key.SERVER_CUSTOM) editCustomConfig else editCustomOutbound).launch(Intent(this, ConfigEditActivity::class.java).putExtra("key", key))
    }

    private fun customEdited(key: String) {
        val value = DataStore.profileCacheStore.getString(key) ?: return
        afterLoad {
            draft = draft!! + (key to value)
            notKept = notKept - key
        }
    }

    // The bar menu's item that edits the custom configuration [key].
    private fun customTitle(key: String) = getString(if (key == Key.SERVER_CUSTOM) R.string.custom_config_json else R.string.custom_outbound_json)

    private fun confirmDelete() {
        val entity = stored ?: return
        DeleteDialogFragment().apply {
            arg(ProfileIdArg(entity.id, entity.groupId, tailscaleTarget))
            key()
        }.show(supportFragmentManager, null)
    }

    // Whether the shown fields hold what can be saved; opens More options when one under it does not. A custom
    // configuration that was not kept says to set it again from the menu.
    private fun check(values: Map<String, String>): Boolean {
        val rendered = schema.mapNotNull(SettingItem::key)
        // A lost value of a field no row shows (a Tailcat key pair) is wrong too: its editor says so where it shows it.
        val wrong = boundFields.filter { (it.key in rendered && shows(it.key, values) && error(it, values) != null) || (it.key !in rendered && it.key !in customKeys && it.key in notKept) }
        if (wrong.any { it.key in folded() }) more = true
        val custom = customKeys.filter { it in notKept }
        if (custom.isNotEmpty()) snackbar(getString(R.string.profile_editor_custom_not_kept, custom.joinToString { customTitle(it) })).show()
        if (wrong.isEmpty() && custom.isEmpty()) preview(values)?.let(::beanProblem)?.let { problem -> snackbar(problem).show() } ?: return true
        return false
    }

    // Set from the first Save until the screen closes or says what to fix, so that a second tap can't store it twice;
    // also on a screen rebuilt meanwhile. The form takes no edits meanwhile.
    private var saving by mutableStateOf(false)

    /** What a save ended with: a refusal to show, or null; whether it wrote; and what the editor asked of it. */
    private class SaveOutcome(val refusal: String?, val changed: Boolean, val followUp: String?)

    /** Checks the form and stores it; [followUp], handed to [saved] when the save ends, belongs to this save only. */
    @OptIn(DelicateCoroutinesApi::class)
    internal fun save(followUp: String? = null) {
        // Before the draft loads, or while a lookup holds it, the save waits its turn.
        if (draft == null || holds > 0) return afterLoad { save(followUp) }
        val values = draft ?: return
        val bean = loaded ?: return
        if (saving || !check(values)) return
        val original = original
        val fields = boundFields
        val changed = editingId == 0L || values != original
        // Not tied to the screen: a save that started finishes, as the screen closes.
        val write = GlobalScope.async(Dispatchers.Default) {
            saveGate?.invoke()
            val refusal = try {
                if (editingId == 0L) {
                    val group = targetGroup.takeIf { it > 0L }
                        ?: GroupManager.createGroup(ProxyGroup(name = intent.getStringExtra(EXTRA_NEW_PROXY_LIST), type = GroupType.PROXIES)).id

                    @Suppress("UNCHECKED_CAST")
                    val created = (bean.clone() as B).apply { for (field in fields) values[field.key]?.takeIf(field::valid)?.let { field.write(this, it) } }
                    ProfileManager.createProfile(group, created)
                    null
                } else if (values != original) {
                    updateStored(kindOf(bean), values, original, fields)
                } else {
                    null
                }
            } catch (e: Exception) {
                Logs.w(e)
                e.readableMessage
            }
            SaveOutcome(refusal, changed && refusal == null, followUp)
        }
        synchronized(saves) { saves[openKey] = write }
        follow(write)
    }

    // Closes when [write] has stored the profile, or shows its refusal.
    private fun follow(write: Deferred<SaveOutcome>) {
        saving = true
        lifecycleScope.launch {
            val outcome = write.await()
            synchronized(saves) { saves.remove(openKey) }
            val refusal = outcome.refusal
            if (refusal == null) {
                saved(outcome.changed, outcome.followUp)
                return@launch finish()
            }
            saving = false
            snackbar(refusal).show()
        }
    }

    /**
     * Writes the form over the stored profile; off the main thread. A refusal to show, or null. By default [update]; an
     * editor with rules of its own for its profile writes it its own way.
     */
    protected open suspend fun updateStored(kind: String, values: Map<String, String>, original: Map<String, String>, fields: List<ProfileField<B>>): String? = update(kind, values, original, fields)

    /**
     * Writes what [values] changed from [original] over the profile as stored now, read and written in one transaction,
     * through the pipeline a save runs ([stores]). Every field changed there (stored now differs from [original]) must
     * read back from the merge as it stands there, also one this editor changed too; every field changed here must read
     * back as it does from [original] with this editor's changes alone; and the merged profile must be one the form allows
     * ([adjust] leaves it as it is) unless the stored one was not either. Otherwise nothing is written. A refusal to show,
     * or null.
     */
    @Suppress("UNCHECKED_CAST")
    protected suspend fun update(kind: String, values: Map<String, String>, original: Map<String, String>, fields: List<ProfileField<B>>): String? {
        var conflict = false
        var invalid: String? = null
        val byKey = fields.associateBy { it.key }
        val local = fields.filter { !it.same(values[it.key], original[it.key]) && it.valid(values[it.key].orEmpty()) }.associate { it.key to values.getValue(it.key) }
        if (local.isEmpty()) return null
        // What this editor's changes alone store: a drop they cause (a password for key sign-in) is theirs to make.
        val alone = stores(baseline(original, fields), original, local, fields)
        val written = ProfileDatabase.instance.runInTransaction(
            Callable {
                val row = ProfileDatabase.proxyDao.getById(editingId) ?: return@Callable null
                val now = row.requireBean()
                if (kindOf(now) != kind) {
                    conflict = true
                    return@Callable null
                }
                fun readAll(bean: AbstractBean) = fields.associate { it.key to it.read(bean as B) }
                val there = readAll(now)
                val merged = stores(now as B, there, local, fields)
                val overwritten = fields.any { !it.same(there[it.key], original[it.key]) && !it.same(merged[it.key], there[it.key]) }
                val lost = local.keys.any { !byKey.getValue(it).same(merged[it], alone[it]) }
                if (overwritten || lost || (adjust(merged) != merged && adjust(there) == there)) {
                    conflict = true
                    return@Callable null
                }
                // The merged profile must be one this editor saves.
                invalid = beanProblem(now as B)
                if (invalid != null) return@Callable null
                ProfileDatabase.proxyDao.updateProxy(row.putBean(now))
                row
            },
        )
        if (conflict) return getString(R.string.profile_editor_conflict)
        invalid?.let { return it }
        // A profile deleted meanwhile has nothing to save to; the editor closes.
        written ?: return null
        if (!DnsSettings.local && written.id == DataStore.selectedProxy) NekoBox.stopService()
        // Where it left from was measured with the old settings.
        DataStore.forgetProxyExits(listOf(written.id))
        ProfileManager.postUpdate(written)
        return null
    }

    class DeleteDialogFragment : AlertDialogFragment<ProfileIdArg, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.delete_confirm_prompt)
            setPositiveButton(R.string.yes) { _, _ -> (requireActivity() as ProfileEditorActivity<*>).deleteConfirmed(arg) }
            setNegativeButton(R.string.no, null)
        }
    }

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                val activity = requireActivity() as ProfileEditorActivity<*>
                with(activity) { afterLoad { save() } }
            }
            setNegativeButton(R.string.no) { _, _ -> requireActivity().finish() }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    /** The profile a Delete confirmation is about, as the editor showed it. */
    @Parcelize
    data class ProfileIdArg(val profileId: Long, val groupId: Long, val tailscale: TailscaleTarget? = null) : Parcelable

    companion object {
        /** The stored profile an editor opens; none or 0 for a new one. */
        const val EXTRA_PROFILE_ID = "id"

        /** The group a new profile goes to, such as the list open on the Proxies screen; else the import target. */
        const val EXTRA_GROUP_ID = "group"

        /** The name of a first list of proxies, made when the new proxy is saved, so a canceled editor leaves none. */
        const val EXTRA_NEW_PROXY_LIST = "newProxyList"

        private const val DRAFT = "draft"
        private const val ORIGINAL = "original"
        private const val MORE = "more"
        private const val GROUP = "group"
        private const val OPEN_KEY = "openKey"
        private const val LOST = "lostFields"
        private const val KIND = "kind"
        private const val WORDS = 120L

        // A value longer than this, about 64 KiB as the state's UTF-16, is not put in saved state.
        private const val MAX_SAVED_CHARS = 32 * 1024

        // Each open's full draft, secrets included, kept in this process only: the saved state leaves the secrets out.
        private val heldDrafts = HashMap<String, Held>()

        // Each open's save under way, until a screen of that open has seen it end.
        private val saves = HashMap<String, Deferred<SaveOutcome>>()

        /** Tests: runs before a draft's profile is read, and before a save writes, to hold either back. */
        @androidx.annotation.VisibleForTesting
        internal var loadGate: (suspend () -> Unit)? = null

        @androidx.annotation.VisibleForTesting
        internal var saveGate: (suspend () -> Unit)? = null

        // The custom configurations, edited in the code editor from the bar's menu; they can hold credentials.
        private val customKeys = setOf(Key.SERVER_CUSTOM_OUTBOUND, Key.SERVER_CUSTOM)
        private val customFields = listOf(
            textField(Key.SERVER_CUSTOM_OUTBOUND, AbstractBean::customOutboundJson, secret = true),
            textField(Key.SERVER_CUSTOM, AbstractBean::customConfigJson, secret = true),
        )
    }
}

/** An editor's actions that wait for its draft ([ProfileEditorActivity.afterLoad]), kept across a rebuild of the screen. */
class PendingActions : ViewModel() {
    internal val actions = ArrayDeque<(ProfileEditorActivity<*>) -> Unit>()
}
