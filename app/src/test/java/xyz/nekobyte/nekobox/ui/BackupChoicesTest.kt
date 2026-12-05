package xyz.nekobyte.nekobox.ui

import android.app.Application
import android.os.Parcel
import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The export sections: each toggle applies to the stored value, and a rules-only choice outlives the process. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupChoicesTest {
    @Test
    fun everySectionIsTickedAtFirst() = assertEquals(BackupSections(profiles = true, rules = true, settings = true), BackupChoices(SavedStateHandle()).sections.value)

    @Test
    fun twoTogglesInARowLeaveBothUnticked() {
        val choices = BackupChoices(SavedStateHandle())
        choices.toggle(BackupSection.PROFILES)
        choices.toggle(BackupSection.SETTINGS)
        assertEquals(BackupSections(profiles = false, rules = true, settings = false), choices.sections.value)
    }

    @Test
    fun aFreshModelRestoredFromTheSavedStateKeepsARulesOnlyChoice() {
        val handle = SavedStateHandle()
        BackupChoices(handle).apply {
            toggle(BackupSection.PROFILES)
            toggle(BackupSection.SETTINGS)
        }
        // Through a parcel, as the saved state outlives the process.
        val parcel = Parcel.obtain()
        val restored = try {
            parcel.writeBundle(handle.savedStateProvider().saveState())
            parcel.setDataPosition(0)
            parcel.readBundle(javaClass.classLoader)
        } finally {
            parcel.recycle()
        }
        val fresh = BackupChoices(SavedStateHandle.createHandle(restored, null))
        assertEquals(BackupSections(profiles = false, rules = true, settings = false), fresh.sections.value)
    }
}
