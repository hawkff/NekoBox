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

/** The WebDAV settings screen's draft, kept while the screen is rebuilt; the password stays in memory only. */
internal class WebDAVSettingsModel : ViewModel() {
    var draft: WebDAVSettingsDraft? = null

    /** Fields changed before the app was closed that were not kept (the password, a server with a login, an oversized value): each asks to be entered again. */
    var notKept by mutableStateOf(emptySet<String>())
    var saving by mutableStateOf(false)

    /** What a save ended with, for whichever screen shows then: null when it saved, else why it did not. */
    val saved = Channel<String?>(Channel.BUFFERED)

    fun save() {
        val draft = draft ?: return
        if (saving) return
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
}

/**
 * The WebDAV server, login and backup folder in the house editor form. Nothing is stored until Save, which writes the
 * whole endpoint at once, or says it was changed elsewhere; leaving with changes asks first. Test connection checks the
 * endpoint as shown without saving it. The draft survives the screen being rebuilt, also in a new process, but for the
 * password, which is kept in memory only. In a new process the stored password is used again only while the stored
 * endpoint still is the one the draft was made from (a salted digest of its four fields in the saved state says so);
 * otherwise, and when the password had been changed, Test and Save wait for it to be entered again. A server address
 * with a login in it and oversized values stay out of the saved state too and ask to be entered again.
 */
class WebDAVSettingsActivity : ThemedActivity() {

    private val model: WebDAVSettingsModel by viewModels()
    private lateinit var draft: WebDAVSettingsDraft

    // The endpoint as shown, read again after each edit.
    private var values by mutableStateOf<Map<String, String?>>(emptyMap())
    private var asking by mutableStateOf(false)
    private var testing by mutableStateOf(false)

    private fun needSave() = draft.changed || model.notKept.isNotEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        draft = model.draft ?: restore(savedInstanceState).also { model.draft = it }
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

    private fun save() {
        // A field that was not kept is entered again first; its field says so.
        if (model.notKept.isEmpty()) model.save()
    }

    /** The endpoint Test connection checks: the one shown, or null while a field that was not kept waits to be entered. */
    internal fun endpointToTest() = values.takeIf { model.notKept.isEmpty() }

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

    // A new process: the stored endpoint, with its password, only if it still is the one the draft was made from.
    private fun restore(state: Bundle?): WebDAVSettingsDraft {
        val stored = DataStore.configurationStore.getStrings(WebDAVEndpoint.KEYS)
        val salt = state?.getByteArray(SALT) ?: return WebDAVSettingsDraft(opened = stored)
        fun Bundle.read() = keySet().associateWith { getString(it) }
        val unchanged = digest(salt, stored).contentEquals(state.getByteArray(DIGEST))
        val lost = state.getStringArrayList(NOT_KEPT).orEmpty().toSet()
        model.notKept = if (unchanged) lost else lost + Key.WEBDAV_PASSWORD
        // Changed elsewhere: the draft shows what it was made from, without a password, and Save reports the conflict.
        val opened = if (unchanged) stored else state.getBundle(OPENED)?.read().orEmpty() + (Key.WEBDAV_PASSWORD to null)
        return WebDAVSettingsDraft(opened = opened, edits = state.getBundle(EDITED)?.read().orEmpty())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val opened = draft.openedValues
        val edits = draft.editedValues.filter { (key, value) -> value != opened[key] }

        // The password, a server address with a login in it and oversized values are left out.
        fun keeps(key: String, value: String?) = key != Key.WEBDAV_PASSWORD && value.orEmpty().length <= MAX_SAVED_CHARS && !(key == Key.WEBDAV_SERVER && hasLogin(value))
        fun Map<String, String?>.kept() = Bundle().also { bundle -> for ((key, value) in this) if (keeps(key, value)) bundle.putString(key, value) }
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        outState.putByteArray(SALT, salt)
        outState.putByteArray(DIGEST, digest(salt, opened))
        outState.putBundle(OPENED, opened.kept())
        outState.putBundle(EDITED, edits.kept())
        outState.putStringArrayList(NOT_KEPT, ArrayList(model.notKept + edits.filter { (key, value) -> !keeps(key, value) }.keys))
    }

    private companion object {
        const val OPENED = "opened"
        const val EDITED = "edited"
        const val NOT_KEPT = "notKept"
        const val SALT = "endpointSalt"
        const val DIGEST = "endpointDigest"

        // A value longer than this, about 64 KiB as the state's UTF-16, is not put in saved state.
        const val MAX_SAVED_CHARS = 32 * 1024

        // A login in the server address (user:password@host), which WebDAVEndpoint refuses anyway.
        private val LOGIN = Regex("^[^/?#]*//[^/?#]*@")

        fun hasLogin(server: String?) = server != null && LOGIN.containsMatchIn(server)

        /** A salted digest of the endpoint's four fields: whether the stored endpoint is the one a draft was made from. */
        fun digest(salt: ByteArray, endpoint: Map<String, String?>): ByteArray = MessageDigest.getInstance("SHA-256").run {
            update(salt)
            for (key in WebDAVEndpoint.KEYS) {
                val value = endpoint[key]
                // Length-prefixed, null apart from empty: no two endpoints read the same.
                update(if (value == null) byteArrayOf(0) else byteArrayOf(1) + value.length.toString().toByteArray() + byteArrayOf(':'.code.toByte()) + value.toByteArray())
            }
            digest()
        }

        // The folder WebDAVEndpoint uses while none is set.
        const val DEFAULT_PATH = "NekoBox"
    }
}
