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
import xyz.nekobyte.nekobox.Key
import xyz.nekobyte.nekobox.R
import xyz.nekobyte.nekobox.database.DataStore
import xyz.nekobyte.nekobox.databinding.LayoutWebdavSettingsBinding
import xyz.nekobyte.nekobox.ktx.onMainDispatcher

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

        // The fields are saved together, when the screen goes or the connection is tested, never one by one: nothing
        // pairs a new server with the old login.
        private val edits = HashMap<String, String?>()
        private val draft = object : PreferenceDataStore() {
            override fun getString(key: String, defValue: String?) = if (key in edits) edits[key] ?: defValue else DataStore.configurationStore.getString(key, defValue)

            override fun putString(key: String, value: String?) {
                edits[key] = value
            }
        }

        private fun saveEdits() {
            if (edits.isEmpty()) return
            DataStore.configurationStore.putStrings(edits.toMap())
            edits.clear()
        }

        override fun onPause() {
            saveEdits()
            super.onPause()
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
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
                    saveEdits()
                    WebDAVClient().check(WebDAVEndpoint.current())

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
