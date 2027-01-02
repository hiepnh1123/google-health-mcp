package dev.cloudsaver.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Downloads a file with a progress dialog and opens, saves or shares it. Create it with the activity. */
class FileActions(private val activity: AppCompatActivity, private val onFailure: (Exception) -> Unit) {
    /** The downloaded file waiting for the user to choose where to save it. */
    private var saving: File? = null

    private val chooseTarget = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val target = result.data?.data ?: return@registerForActivityResult
        val source = saving ?: return@registerForActivityResult
        activity.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = activity.contentResolver.openOutputStream(target) ?: throw IOException("Cannot write")
                    output.use { out -> source.inputStream().use { it.copyTo(out) } }
                }
                toast(R.string.saved_to_phone)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure(e)
            }
        }
    }

    init {
        // Android may drop the app from memory while the user picks a folder.
        activity.savedStateRegistry.registerSavedStateProvider(STATE) {
            Bundle().apply { putString(STATE, saving?.path) }
        }
        activity.addOnContextAvailableListener {
            saving = activity.savedStateRegistry.consumeRestoredStateForKey(STATE)?.getString(STATE)?.let(::File)
        }
    }

    /** Runs [fetch] off the main thread behind a dialog with a cancel button, then [use]. */
    fun download(name: String, fetch: (progress: (Long, Long) -> Unit) -> File, use: (File) -> Unit) {
        val bar = LinearProgressIndicator(activity).apply { isIndeterminate = true }
        val margin = (24 * activity.resources.displayMetrics.density).toInt()
        val frame = FrameLayout(activity).apply {
            setPadding(margin, margin, margin, 0)
            addView(bar)
        }
        var job: Job? = null
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.downloading)
            .setMessage(name)
            .setView(frame)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> job?.cancel() }
            .show()
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        job = activity.lifecycleScope.launch {
            try {
                var lastPercent = -1
                val file = runInterruptible(Dispatchers.IO) {
                    fetch { received, total ->
                        val percent = if (total <= 0) 0 else (received * 100 / total).toInt().coerceAtMost(100)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            activity.runOnUiThread { bar.setProgressCompat(percent, true) }
                        }
                    }
                }
                dialog.dismiss()
                use(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive() // A cancelled request fails like a network error; that is no news to the user.
                onFailure(e)
            } finally {
                dialog.dismiss()
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    fun view(file: File) = start(
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(activity.app.downloads.uri(file), activity.app.downloads.mimeType(file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
    )

    fun share(file: File) {
        val uri = activity.app.downloads.uri(file)
        val intent = Intent(Intent.ACTION_SEND)
            .setType(activity.app.downloads.mimeType(file))
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri(null, uri)
        start(Intent.createChooser(intent, null))
    }

    fun save(file: File) {
        saving = file
        chooseTarget.launch(
            Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(activity.app.downloads.mimeType(file))
                .putExtra(Intent.EXTRA_TITLE, file.name),
        )
    }

    private fun start(intent: Intent) {
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast(R.string.no_viewer)
        }
    }

    private fun toast(text: Int) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private companion object {
        const val STATE = "fileActions"
    }
}
