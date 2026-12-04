package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import android.text.InputType
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.database.preference.RoomPreferenceDataStore
import xyz.nekobyte.nekobox.databinding.LayoutWebdavSettingsBinding
import xyz.nekobyte.nekobox.ktx.Logs
import xyz.nekobyte.nekobox.ktx.app
import xyz.nekobyte.nekobox.ktx.onMainDispatcher
import xyz.nekobyte.nekobox.ktx.readableMessage
import xyz.nekobyte.nekobox.ktx.runOnDefaultDispatcher

/**
 * The WebDAV settings screen's edits over the endpoint it opened with. They are saved as one complete endpoint, all four
 * fields together, and only while the stored endpoint still is the one the editor opened with: an edit never lands on an
 * endpoint changed elsewhere meanwhile (as `settings.set` switching the server).
 */
internal class WebDAVSettingsDraft(private val store: RoomPreferenceDataStore = DataStore.configurationStore) : PreferenceDataStore() {
    @Volatile
    private var opened = store.getStrings(WebDAVEndpoint.KEYS)

    // Typed on the screen while a save may be writing; guarded by itself.
    private val edits = HashMap<String, String?>()
    private val saving = Mutex()

    val hasEdits get() = synchronized(edits) { edits.isNotEmpty() }

    override fun getString(key: String, defValue: String?) = synchronized(edits) { if (key in edits) edits[key] else opened[key] } ?: defValue

    override fun putString(key: String, value: String?) {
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

class WebDAVSettingsActivity : ThemedActivity() {

    private lateinit var binding: LayoutWebdavSettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = LayoutWebdavSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.apply {
            setTitle(R.string.webdav_settings)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_close)
        }

        supportFragmentManager.beginTransaction()
            .replace(R.id.settings, WebDAVSettingsFragment())
            .commit()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    class WebDAVSettingsFragment :
        PreferenceFragmentCompat(),
        PreferenceFragmentCompat.OnPreferenceStartFragmentCallback {
        private var lastClickTime = 0L
        private val DEBOUNCE_TIME = 1000L // no repeated clicks allowed within 1 second
        private var isFragmentAlive = true

        private fun isClickAllowed(): Boolean {
            val currentTime = System.currentTimeMillis()
            val isAllowed = currentTime - lastClickTime > DEBOUNCE_TIME
            if (isAllowed) {
                lastClickTime = currentTime
            }
            return isAllowed
        }

        override fun onDestroy() {
            isFragmentAlive = false
            super.onDestroy()
        }

        private lateinit var draft: WebDAVSettingsDraft

        override fun onPause() {
            if (draft.hasEdits) {
                val edited = draft
                // Saved even as the screen closes; the result is said on whichever screen shows then.
                runOnDefaultDispatcher {
                    val failure = try {
                        if (edited.save() == null) app.getString(R.string.webdav_settings_changed) else null
                    } catch (e: Exception) {
                        Logs.w(e)
                        e.readableMessage
                    }
                    if (failure != null) onMainDispatcher { MessageStore.showMessage(failure) }
                }
            }
            super.onPause()
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            draft = WebDAVSettingsDraft()
            preferenceManager.preferenceDataStore = draft
            addPreferencesFromResource(R.xml.webdav_preferences)

            findPreference<EditTextPreference>(Key.WEBDAV_SERVER)?.apply {
                setOnBindEditTextListener { editText ->
                    editText.setSingleLine()
                    editText.setSelection(editText.text.length)
                }
                summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
            }

            findPreference<EditTextPreference>(Key.WEBDAV_USERNAME)?.apply {
                setOnBindEditTextListener { editText ->
                    editText.setSingleLine()
                    editText.setSelection(editText.text.length)
                }
                summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
            }

            findPreference<EditTextPreference>(Key.WEBDAV_PASSWORD)?.apply {
                setOnBindEditTextListener { editText ->
                    editText.setSingleLine()
                    editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    editText.setSelection(editText.text.length)
                }
                // use the hidden summary style consistent with other password fields
                summaryProvider = GroupSettingsActivity.PasswordSummaryProvider
            }

            findPreference<EditTextPreference>(Key.WEBDAV_PATH)?.apply {
                setOnBindEditTextListener { editText ->
                    editText.setSingleLine()
                    editText.setSelection(editText.text.length)
                }
                summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
            }

            findPreference<Preference>("webdavTest")?.setOnPreferenceClickListener {
                if (isClickAllowed()) {
                    testWebDAV()
                } else {
                    Snackbar.make(requireView(), R.string.webdav_test_wait, Snackbar.LENGTH_SHORT).show()
                }
                true
            }
        }

        // Ends with the screen: leaving it cancels the requests, also while a response is read.
        private fun testWebDAV() {
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    // Exactly the endpoint the editor shows, and only while it is still the stored one.
                    val saved = draft.save() ?: throw Exception(getString(R.string.webdav_settings_changed))
                    WebDAVClient().check(WebDAVEndpoint.of(saved))

                    onMainDispatcher {
                        if (!isFragmentAlive) return@onMainDispatcher
                        Snackbar.make(
                            requireView(),
                            getString(R.string.webdav_test_success),
                            Snackbar.LENGTH_SHORT,
                        ).show()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onMainDispatcher {
                        if (!isFragmentAlive) return@onMainDispatcher
                        Snackbar.make(
                            requireView(),
                            getString(R.string.webdav_test_failed, e.message),
                            Snackbar.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        }

        override fun onPreferenceStartFragment(caller: PreferenceFragmentCompat, pref: Preference): Boolean = false
    }
}
