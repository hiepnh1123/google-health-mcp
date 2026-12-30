package dev.cloudsaver.app

import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.cloudsaver.core.Folder
import dev.cloudsaver.core.SignInRequiredException
import dev.cloudsaver.core.safeFileName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Walks the iCloud Drive folders in dialogs until the user picks one. */
class FolderPicker(
    private val activity: AppCompatActivity,
    private val onSignInRequired: () -> Unit,
    private val onPicked: (Destination) -> Unit,
) {
    private val drive get() = activity.app.drive

    fun show() = open(listOf(Folder.ROOT))

    private fun open(path: List<Folder>): Unit = load({ drive.listFolders(drive.openSession(), path.last()) }) { folders ->
        val parent = if (path.size > 1) listOf(activity.getString(R.string.up)) else emptyList()
        val labels = parent + folders.map { "📁 ${it.name}" }
        MaterialAlertDialogBuilder(activity)
            .setTitle(path.readable())
            .setItems(labels.toTypedArray()) { _, index ->
                val folder = folders.getOrNull(index - parent.size)
                open(if (folder == null) path.dropLast(1) else path + folder)
            }
            .setPositiveButton(R.string.choose_here) { _, _ ->
                onPicked(Destination(path.last().documentId, path.readable()))
            }
            .setNeutralButton(R.string.new_folder) { _, _ -> askName(path) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askName(path: List<Folder>) {
        val input = EditText(activity).apply {
            setHint(R.string.folder_name)
            isSingleLine = true
        }
        val margin = (24 * activity.resources.displayMetrics.density).toInt()
        val frame = FrameLayout(activity).apply {
            setPadding(margin, 0, margin, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.new_folder)
            .setView(frame)
            .setPositiveButton(R.string.done) { _, _ ->
                if (input.text.isBlank()) {
                    open(path)
                } else {
                    val name = safeFileName(input.text.toString())
                    load({ drive.createFolder(drive.openSession(), path.last(), name) }) { open(path + it) }
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> open(path) }
            .show()
    }

    private fun <T> load(work: () -> T, then: (T) -> Unit) {
        val waiting: AlertDialog = MaterialAlertDialogBuilder(activity)
            .setMessage(R.string.loading).setCancelable(false).show()
        activity.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { work() }
                waiting.dismiss()
                then(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignInRequiredException) {
                onSignInRequired()
            } catch (e: Exception) {
                Toast.makeText(activity, e.message ?: e.toString(), Toast.LENGTH_LONG).show()
            } finally {
                waiting.dismiss()
            }
        }
    }

    private fun List<Folder>.readable() = joinToString(" / ") { it.name }
}
