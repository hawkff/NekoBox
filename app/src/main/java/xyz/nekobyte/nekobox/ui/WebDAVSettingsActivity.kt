package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ui.compose.BarButton
import xyz.nekobyte.nekobox.ui.compose.DialogButton
import xyz.nekobyte.nekobox.ui.compose.EditorField
import xyz.nekobyte.nekobox.ui.compose.EditorForm
import xyz.nekobyte.nekobox.ui.compose.EditorNote
import xyz.nekobyte.nekobox.ui.compose.NekoDialog
import xyz.nekobyte.nekobox.ui.compose.NekoTheme
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The WebDAV settings screen's edits over the endpoint it opened with. They are saved as one complete endpoint, all four
 * fields together, and only while the stored endpoint still is the one the editor opened with: an edit never lands on an
 * endpoint changed elsewhere meanwhile (as `settings.set` switching the server).
 */
internal class WebDAVSettingsDraft(
    private val store: RoomPreferenceDataStore = DataStore.configurationStore,
    opened: Map<String, String?> = store.getStrings(WebDAVEndpoint.KEYS),
    edits: Map<String, String?> = emptyMap(),
) {
    @Volatile
    private var opened = opened

    // Typed on the screen while a save may be writing; guarded by itself.
    private val edits = HashMap(edits)
    private val saving = Mutex()

    val hasEdits get() = synchronized(edits) { edits.isNotEmpty() }

    /** The endpoint as the editor opened it, or as its last save wrote it. */
    val openedValues get() = opened

    /** The edits not saved yet, by key. */
    val editedValues get() = synchronized(edits) { edits.toMap() }

    /** Whether the endpoint shown differs from the one opened. */
    val changed get() = synchronized(edits) { edits.any { (key, value) -> opened[key] != value } }

    fun getString(key: String, defValue: String?) = synchronized(edits) { if (key in edits) edits[key] else opened[key] } ?: defValue

    fun putString(key: String, value: String?) {
        synchronized(edits) { edits[key] = value }
    }

    /**
     * The complete endpoint saved, or null when the stored one changed since the editor opened: nothing is saved then.
     * Saves run one at a time; an edit made while one writes stays pending for the next.
     */
    suspend fun save(): Map<String, String?>? = saving.withLock {
        val written = synchronized(edits) { edits.toMap() }
        val complete = opened + written
        if (!store.putStringsIf(opened, complete)) return@withLock null
        opened = complete
        synchronized(edits) {
            for ((key, value) in written) if (edits.containsKey(key) && edits[key] == value) edits.remove(key)
        }
        complete
    }
}

/**
 * The WebDAV settings screen's draft, kept while the screen is rebuilt; the password stays in memory only. [fingerprint]
 * is a salted digest of the endpoint as stored when the editor opened, all four fields: Save and Test go ahead only while
 * the stored endpoint still has it.
 */
internal class WebDAVSettingsModel : ViewModel() {
    var draft: WebDAVSettingsDraft? = null
    var salt = ByteArray(0)
    var fingerprint = ByteArray(0)

    /** Fields that were not kept when the app was closed (the password always): each asks to be entered again. */
    var notKept by mutableStateOf(emptySet<String>())

    /** The stored endpoint is no longer the one the editor opened with: nothing is saved or tested until it is reloaded. */
    var conflict by mutableStateOf(false)
    var saving by mutableStateOf(false)

    /** What a save ended with, for whichever screen shows then: null when it saved, else why it did not. */
    val saved = Channel<String?>(Channel.BUFFERED)

    /** Edits [stored], the endpoint as stored now. */
    fun open(stored: Map<String, String?>) {
        draft = WebDAVSettingsDraft(opened = stored)
        salt = ByteArray(16).also(SecureRandom()::nextBytes)
        fingerprint = digest(salt, stored)
        notKept = emptySet()
        conflict = false
    }

    /** Whether the stored endpoint still is the one the editor opened with; if not, [conflict] says so from now on. */
    fun stillOpened(): Boolean {
        if (!digest(salt, DataStore.configurationStore.getStrings(WebDAVEndpoint.KEYS)).contentEquals(fingerprint)) conflict = true
        return !conflict
    }

    fun save() {
        val draft = draft ?: return
        if (saving) return
        if (!stillOpened()) return
        saving = true
        viewModelScope.launch {
            val failure = try {
                if (draft.save() == null) app.getString(R.string.webdav_settings_changed) else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                e.readableMessage
            }
            saving = false
            saved.send(failure)
        }
    }

    companion object {
        /** A salted digest of an endpoint's four fields, length-prefixed so that no two endpoints read the same. */
        fun digest(salt: ByteArray, endpoint: Map<String, String?>): ByteArray = MessageDigest.getInstance("SHA-256").run {
            update(salt)
            for (key in WebDAVEndpoint.KEYS) {
                val value = endpoint[key]
                update(if (value == null) byteArrayOf(0) else byteArrayOf(1) + value.length.toString().toByteArray() + byteArrayOf(':'.code.toByte()) + value.toByteArray())
            }
            digest()
        }
    }
}

/**
 * The WebDAV server, login and backup folder in the house editor form. Nothing is stored until Save, which writes the
 * whole endpoint at once; leaving with changes asks first. Test connection checks the endpoint as shown without saving
 * it. Save and Test go ahead only while the stored endpoint is still the one the editor opened with (any of its four
 * fields changed elsewhere stops them, and the screen offers to load the stored one). The draft survives the screen
 * being rebuilt, also in a new process, but for the password, which is kept in memory only and asked for again in a new
 * process; a server address with an @ in it and oversized values are not kept either and ask to be entered again.
 */
class WebDAVSettingsActivity : ThemedActivity() {

    private val model: WebDAVSettingsModel by viewModels()
    private val draft get() = model.draft!!

    // The endpoint as shown, read again after each edit.
    private var values by mutableStateOf<Map<String, String?>>(emptyMap())
    private var asking by mutableStateOf(false)
    private var testing by mutableStateOf(false)

    private fun needSave() = draft.changed || model.notKept.isNotEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (model.draft == null) restore(savedInstanceState)
        values = draft.openedValues + draft.editedValues
        onBackPressedDispatcher.addCallback(this) { if (needSave()) asking = true else finish() }
        lifecycleScope.launch {
            for (failure in model.saved) if (failure == null) finish() else snackbar(failure).show()
        }
        setComposeContent {
            NekoTheme {
                EditorForm(
                    stringResource(R.string.webdav_settings),
                    onBackPressedDispatcher::onBackPressed,
                    R.drawable.ic_close,
                    stringResource(R.string.close),
                    null,
                    actions = { glass -> BarButton(R.drawable.ic_check, stringResource(R.string.apply), ::save, glass = glass) },
                ) {
                    if (model.conflict) {
                        EditorNote(stringResource(R.string.webdav_settings_changed), Modifier.padding(top = 12.dp))
                        TextButton(::reload) { Text(stringResource(R.string.webdav_settings_reload)) }
                    }
                    val notKept = stringResource(R.string.profile_editor_not_kept)
                    fun error(key: String) = if (key in model.notKept) notKept else null
                    EditorField(values[Key.WEBDAV_SERVER].orEmpty(), { edit(Key.WEBDAV_SERVER, it) }, stringResource(R.string.webdav_server), error = error(Key.WEBDAV_SERVER), keyboardType = KeyboardType.Uri)
                    EditorField(values[Key.WEBDAV_USERNAME].orEmpty(), { edit(Key.WEBDAV_USERNAME, it) }, stringResource(R.string.webdav_username), error = error(Key.WEBDAV_USERNAME))
                    EditorField(
                        values[Key.WEBDAV_PASSWORD].orEmpty(),
                        { edit(Key.WEBDAV_PASSWORD, it) },
                        stringResource(R.string.webdav_password),
                        error = error(Key.WEBDAV_PASSWORD),
                        secret = true,
                    )
                    // Unset, backups go to the folder named as the field shows.
                    EditorField(values[Key.WEBDAV_PATH] ?: DEFAULT_PATH, { edit(Key.WEBDAV_PATH, it) }, stringResource(R.string.webdav_path), error = error(Key.WEBDAV_PATH))
                    TextButton(::test, Modifier.padding(top = 12.dp), enabled = !testing) { Text(stringResource(R.string.webdav_test)) }
                }
                if (asking) {
                    val close = { asking = false }
                    NekoDialog(close, stringResource(R.string.unsaved_changes_prompt), {
                        DialogButton(stringResource(android.R.string.cancel), onClick = close)
                        DialogButton(stringResource(R.string.no)) {
                            close()
                            finish()
                        }
                        DialogButton(stringResource(R.string.yes)) {
                            close()
                            save()
                        }
                    }) {}
                }
            }
        }
    }

    internal fun edit(key: String, value: String) {
        if (model.saving) return
        draft.putString(key, value)
        model.notKept -= key
        values = draft.openedValues + draft.editedValues
    }

    // The stored endpoint, as on opening the screen; the draft is dropped.
    private fun reload() {
        model.open(DataStore.configurationStore.getStrings(WebDAVEndpoint.KEYS))
        values = draft.openedValues
    }

    private fun save() {
        // A field that was not kept is entered again first; its field says so.
        if (model.notKept.isNotEmpty()) return
        if (model.stillOpened()) model.save() else snackbar(R.string.webdav_settings_changed).show()
    }

    /**
     * The endpoint Test connection checks: the one shown, or null while a field that was not kept waits to be entered or
     * the stored endpoint is no longer the one the editor opened with.
     */
    internal fun endpointToTest() = values.takeIf { model.notKept.isEmpty() && model.stillOpened() }

    // Exactly the endpoint the editor shows; nothing is saved. Leaving the screen cancels the requests.
    private fun test() {
        val endpoint = endpointToTest() ?: return
        testing = true
        lifecycleScope.launch {
            val message = try {
                WebDAVClient().check(WebDAVEndpoint.of(endpoint))
                getString(R.string.webdav_test_success)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                getString(R.string.webdav_test_failed, e.message)
            } finally {
                testing = false
            }
            snackbar(message).show()
        }
    }

    // Opened anew, or in a new process: the edits kept, the password asked for again, the stored fields shown only while
    // the stored endpoint still is the one the editor opened with.
    private fun restore(state: Bundle?) {
        val stored = DataStore.configurationStore.getStrings(WebDAVEndpoint.KEYS)
        val salt = state?.getByteArray(SALT)
        val fingerprint = state?.getByteArray(FINGERPRINT)
        if (salt == null || fingerprint == null) return model.open(stored)
        val unchanged = WebDAVSettingsModel.digest(salt, stored).contentEquals(fingerprint)
        val edits = state.getBundle(EDITED)?.let { kept -> kept.keySet().associateWith { kept.getString(it) } }.orEmpty()
        model.draft = WebDAVSettingsDraft(opened = if (unchanged) stored else WebDAVEndpoint.KEYS.associateWith { null }, edits = edits + (Key.WEBDAV_PASSWORD to ""))
        model.salt = salt
        model.fingerprint = fingerprint
        model.notKept = state.getStringArrayList(NOT_KEPT).orEmpty().toSet() + Key.WEBDAV_PASSWORD
        model.conflict = !unchanged
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val opened = draft.openedValues
        val edits = draft.editedValues.filter { (key, value) -> key != Key.WEBDAV_PASSWORD && value != opened[key] }

        // A server address with an @ in it (it may hold a login) and oversized values are left out, to be entered again.
        fun keeps(key: String, value: String?) = value.orEmpty().length <= MAX_SAVED_CHARS && !(key == Key.WEBDAV_SERVER && value.orEmpty().contains('@'))
        outState.putByteArray(SALT, model.salt)
        outState.putByteArray(FINGERPRINT, model.fingerprint)
        outState.putBundle(EDITED, Bundle().also { bundle -> for ((key, value) in edits) if (keeps(key, value)) bundle.putString(key, value) })
        outState.putStringArrayList(NOT_KEPT, ArrayList(model.notKept + edits.filter { (key, value) -> !keeps(key, value) }.keys))
    }

    private companion object {
        const val EDITED = "edited"
        const val NOT_KEPT = "notKept"
        const val SALT = "endpointSalt"
        const val FINGERPRINT = "endpointFingerprint"

        // A value longer than this, about 64 KiB as the state's UTF-16, is not put in saved state.
        const val MAX_SAVED_CHARS = 32 * 1024

        // The folder WebDAVEndpoint uses while none is set.
        const val DEFAULT_PATH = "NekoBox"
    }
}
