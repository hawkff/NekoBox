package xyz.nekobyte.nekobox.ui

import android.os.Bundle
import android.os.Parcelable
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Based on: https://android.googlesource.com/platform/
packages/apps/ExactCalculator/+/8c43f06/src/com/android/calculator2/AlertDialogFragment.java
 */
abstract class AlertDialogFragment<Arg : Parcelable> : AppCompatDialogFragment() {
    companion object {
        private const val KEY_ARG = "arg"
    }
    protected abstract fun AlertDialog.Builder.prepare()

    protected val arg by lazy { requireArguments().getParcelable<Arg>(KEY_ARG)!! }

    private fun args() = arguments ?: Bundle().also { arguments = it }
    fun arg(arg: Arg) = args().putParcelable(KEY_ARG, arg)

    override fun onCreateDialog(savedInstanceState: Bundle?): AlertDialog = MaterialAlertDialogBuilder(requireContext()).also { it.prepare() }.create()
}
