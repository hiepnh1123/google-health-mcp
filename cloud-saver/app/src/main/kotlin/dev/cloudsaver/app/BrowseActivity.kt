package dev.cloudsaver.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import dev.cloudsaver.app.databinding.ActivityBrowseBinding
import dev.cloudsaver.app.databinding.ItemDriveBinding
import dev.cloudsaver.core.DriveItem
import dev.cloudsaver.core.SignInRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Shows what is in iCloud Drive and opens files with the apps on the phone. */
class BrowseActivity : AppCompatActivity() {
    private lateinit var views: ActivityBrowseBinding
    private val path = ArrayDeque(listOf(DriveItem.ROOT))
    private val adapter = Items()
    private var loading: Job? = null

    /** The downloaded file waiting for the user to choose where to save it. */
    private var saving: File? = null

    private val signIn = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) load() else showMessage(getString(R.string.needs_sign_in))
    }
    private val chooseTarget = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val target = result.data?.data ?: return@registerForActivityResult
        val source = saving ?: return@registerForActivityResult
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = contentResolver.openOutputStream(target) ?: throw IOException("Cannot write")
                    output.use { out -> source.inputStream().use { it.copyTo(out) } }
                }
                toast(getString(R.string.saved_to_phone))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        saving = savedInstanceState?.getString(SAVING)?.let(::File)
        views = ActivityBrowseBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.root.padForSystemBars()
        views.list.layoutManager = LinearLayoutManager(this)
        views.list.adapter = adapter
        views.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        views.toolbar.menu.add(R.string.reload).setOnMenuItemClickListener { load(); true }
        views.retry.setOnClickListener { load() }
        onBackPressedDispatcher.addCallback(this) {
            if (path.size == 1) {
                finish()
            } else {
                path.removeLast()
                load()
            }
        }
        lifecycleScope.launch(Dispatchers.IO) { app.downloads.removeOld() }
        load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SAVING, saving?.path)
    }

    private fun load() {
        val folder = path.last()
        views.toolbar.title = folder.name
        views.message.isVisible = false
        views.loading.isVisible = true
        adapter.show(emptyList())
        // Only the latest folder may fill the list, however slowly an earlier one answers.
        loading?.cancel()
        loading = lifecycleScope.launch {
            try {
                val items = runInterruptible(Dispatchers.IO) { app.drive.run { list(openSession(), folder) } }
                adapter.show(items)
                views.loading.isVisible = false
                if (items.isEmpty()) showMessage(getString(R.string.empty_folder))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e)
                showMessage(getString(R.string.load_failed, e.message ?: e.toString()))
            }
        }
    }

    private fun showMessage(text: String) {
        views.loading.isVisible = false
        views.messageText.text = text
        views.message.isVisible = true
    }

    private fun failed(e: Exception) {
        Log.w("Browse", "Request failed", e)
        if (e is SignInRequiredException) {
            signIn.launch(Intent(this, SignInActivity::class.java))
        } else {
            toast(getString(R.string.load_failed, e.message ?: e.toString()))
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    /** Downloads [item] with a progress dialog, then hands the local copy to [use]. */
    private fun download(item: DriveItem, use: (File) -> Unit) {
        val bar = LinearProgressIndicator(this).apply { isIndeterminate = true }
        val margin = (24 * resources.displayMetrics.density).toInt()
        val frame = android.widget.FrameLayout(this).apply {
            setPadding(margin, margin, margin, 0)
            addView(bar)
        }
        var job: Job? = null
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.downloading)
            .setMessage(item.name)
            .setView(frame)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> job?.cancel() }
            .show()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        job = lifecycleScope.launch {
            try {
                var shown = -1
                val file = runInterruptible(Dispatchers.IO) {
                    app.downloads.get(item) { received, total ->
                        val percent = if (total <= 0) 0 else (received * 100 / total).toInt().coerceAtMost(100)
                        if (percent != shown) {
                            shown = percent
                            runOnUiThread { bar.setProgressCompat(percent, true) }
                        }
                    }
                }
                dialog.dismiss()
                use(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e)
            } finally {
                dialog.dismiss()
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun open(item: DriveItem) {
        if (item.isFolder) {
            path.addLast(item)
            load()
            return
        }
        download(item) { file ->
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(app.downloads.uri(file), app.downloads.mimeType(file))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            start(intent)
        }
    }

    private fun share(item: DriveItem) = download(item) { file ->
        val uri = app.downloads.uri(file)
        val intent = Intent(Intent.ACTION_SEND)
            .setType(app.downloads.mimeType(file))
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri(null, uri)
        start(Intent.createChooser(intent, null))
    }

    private fun saveToPhone(item: DriveItem) = download(item) { file ->
        saving = file
        chooseTarget.launch(
            Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(app.downloads.mimeType(file))
                .putExtra(Intent.EXTRA_TITLE, file.name),
        )
    }

    private fun start(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast(getString(R.string.no_viewer))
        }
    }

    private fun details(item: DriveItem): String {
        if (item.isFolder) return getString(R.string.folder)
        val size = if (item.size >= 0) Formatter.formatShortFileSize(this, item.size) else null
        val date = runCatching {
            OffsetDateTime.parse(item.modifiedAt).atZoneSameInstant(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
        }.getOrNull()
        return listOfNotNull(size, date).joinToString(" · ")
    }

    private inner class Items : RecyclerView.Adapter<Row>() {
        private var items = emptyList<DriveItem>()

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun show(new: List<DriveItem>) {
            items = new
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) =
            Row(ItemDriveBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: Row, position: Int) {
            val item = items[position]
            holder.views.run {
                name.text = item.name
                details.text = details(item)
                icon.setImageResource(if (item.isFolder) R.drawable.ic_folder else R.drawable.ic_file)
                root.setOnClickListener { open(item) }
                more.isVisible = !item.isFolder
                more.contentDescription = getString(R.string.more_for, item.name)
                more.setOnClickListener { anchor ->
                    PopupMenu(this@BrowseActivity, anchor).apply {
                        menu.add(R.string.open).setOnMenuItemClickListener { open(item); true }
                        menu.add(R.string.save_to_phone).setOnMenuItemClickListener { saveToPhone(item); true }
                        menu.add(R.string.share).setOnMenuItemClickListener { share(item); true }
                    }.show()
                }
            }
        }
    }

    private class Row(val views: ItemDriveBinding) : RecyclerView.ViewHolder(views.root)

    private companion object {
        const val SAVING = "saving"
    }
}
