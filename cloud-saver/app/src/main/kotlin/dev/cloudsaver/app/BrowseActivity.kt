package dev.cloudsaver.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.util.Log
import android.view.MenuItem
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import dev.cloudsaver.app.databinding.ActivityBrowseBinding
import dev.cloudsaver.app.databinding.ItemDriveBinding
import dev.cloudsaver.core.DriveItem
import dev.cloudsaver.core.ICloudException
import dev.cloudsaver.core.SignInRequiredException
import dev.cloudsaver.core.SortOrder
import dev.cloudsaver.core.parseDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Shows what is in iCloud Drive and opens files with the apps on the phone. */
class BrowseActivity : AppCompatActivity() {
    private lateinit var views: ActivityBrowseBinding
    private val path = ArrayDeque(listOf(DriveItem.ROOT))
    private val adapter = Items()
    private var contents = emptyList<DriveItem>()
    private var loading: Job? = null
    private lateinit var searchItem: MenuItem
    private lateinit var searchBox: SearchView
    private var searching: Job? = null
    private var scanning: Job? = null

    /** The downloaded file waiting for the user to choose where to save it. */
    private var saving: File? = null

    private val signIn = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) reload() else showMessage(getString(R.string.needs_sign_in))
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
                ensureActive() // A cancelled request fails like a network error; that is no news to the user.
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
        views.toolbar.menu.add(R.string.reload).setOnMenuItemClickListener { reload(); true }
        views.retry.setOnClickListener { reload() }
        addSearch()
        addSort()
        onBackPressedDispatcher.addCallback(this) {
            if (searchItem.isActionViewExpanded) {
                searchItem.collapseActionView()
            } else if (path.size == 1) {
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

    private fun addSearch() {
        searchBox = SearchView(views.toolbar.context)
        searchBox.queryHint = getString(R.string.search_hint)
        searchBox.maxWidth = Int.MAX_VALUE
        searchBox.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextChange(text: String) = true.also {
                // Collapsing clears the text; the folder is already on its way back then.
                if (searchItem.isActionViewExpanded) showResults()
            }
            override fun onQueryTextSubmit(text: String) = true.also { searchBox.clearFocus() }
        })
        searchItem = views.toolbar.menu.add(R.string.search)
        searchItem.setIcon(R.drawable.ic_search)
        searchItem.actionView = searchBox
        searchItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS or MenuItem.SHOW_AS_ACTION_COLLAPSE_ACTION_VIEW)
        searchItem.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem) = true.also {
                loading?.cancel()
                startSearch(force = false)
            }
            override fun onMenuItemActionCollapse(item: MenuItem) = true.also {
                searching?.cancel()
                views.searchStatus.isVisible = false
                load()
            }
        })
    }

    private fun addSort() {
        val labels = mapOf(
            SortOrder.NAME_ASC to R.string.sort_name_asc,
            SortOrder.NAME_DESC to R.string.sort_name_desc,
            SortOrder.MODIFIED_NEWEST to R.string.sort_modified_newest,
            SortOrder.MODIFIED_OLDEST to R.string.sort_modified_oldest,
            SortOrder.CREATED_NEWEST to R.string.sort_created_newest,
            SortOrder.CREATED_OLDEST to R.string.sort_created_oldest,
            SortOrder.SIZE_LARGEST to R.string.sort_size_largest,
            SortOrder.SIZE_SMALLEST to R.string.sort_size_smallest,
            SortOrder.TYPE to R.string.sort_type,
        )
        val orders = labels.keys.toList()
        val item = views.toolbar.menu.add(R.string.sort)
        item.setIcon(R.drawable.ic_sort)
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        item.setOnMenuItemClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.sort)
                .setSingleChoiceItems(
                    labels.values.map(::getString).toTypedArray(),
                    orders.indexOf(app.sortOrder),
                ) { dialog, index ->
                    app.sortOrder = orders[index]
                    dialog.dismiss()
                    if (searchItem.isActionViewExpanded) showResults() else showFolder()
                    views.list.scrollToPosition(0)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            true
        }
    }

    /** Shows the loaded folder in the chosen order, without asking iCloud again. */
    private fun showFolder() = adapter.show(app.sortOrder.sort(contents) { it }.map { Shown(it, null) })

    private fun reload() = if (searchItem.isActionViewExpanded) startSearch(force = true) else load()

    private fun startSearch(force: Boolean) {
        views.loading.isVisible = false
        views.message.isVisible = false
        views.searchStatus.isVisible = true
        adapter.show(emptyList())
        showResults()
        // A scan goes on when the search box closes, so it can be picked up again here.
        if (scanning?.isActive == true || (app.index.isFresh && !force)) return
        scanning = lifecycleScope.launch {
            try {
                app.index.restore()
                val updates = launch {
                    while (true) {
                        if (searchItem.isActionViewExpanded) showResults()
                        delay(500)
                    }
                }
                try {
                    app.index.refresh(app.drive)
                } finally {
                    updates.cancel()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (searchItem.isActionViewExpanded) failed(e)
            }
            scanning = null
            if (searchItem.isActionViewExpanded) showResults()
        }
    }

    private fun showResults() {
        val query = searchBox.query.toString()
        searching?.cancel()
        searching = lifecycleScope.launch {
            val index = app.index
            // By name, the closest match is more useful first than the alphabet.
            val order = app.sortOrder.takeIf { it != SortOrder.NAME_ASC }
            val results = withContext(Dispatchers.Default) { index.search(query, order) }
            val scan = scanning?.isActive == true
            views.searchStatus.text = when {
                scan -> getString(R.string.scanning, index.count)
                index.unreadable > 0 -> getString(R.string.searched_partly, index.count, index.unreadable)
                else -> getString(R.string.searched, index.count)
            }
            adapter.show(results.map { Shown(it.item, it.folders) })
            val nothing = results.isEmpty() && query.isNotBlank() && !scan
            views.messageText.setText(R.string.no_results)
            views.message.isVisible = nothing
        }
    }

    private fun load() {
        val folder = path.last()
        views.toolbar.title = folder.name
        views.message.isVisible = false
        views.loading.isVisible = true
        contents = emptyList()
        showFolder()
        // Only the latest folder may fill the list, however slowly an earlier one answers.
        loading?.cancel()
        loading = lifecycleScope.launch {
            try {
                val items = runInterruptible(Dispatchers.IO) { app.drive.run { list(openSession(), folder) } }
                contents = items
                showFolder()
                views.loading.isVisible = false
                if (items.isEmpty()) showMessage(getString(R.string.empty_folder))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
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

    /** The index may be out of date, so look a search result up again before using it. */
    private fun current(shown: Shown): DriveItem {
        val folder = shown.folders?.last() ?: return shown.item
        return app.drive.run { list(openSession(), folder) }.find { it.driveId == shown.item.driveId }
            ?: throw ICloudException(getString(R.string.gone))
    }

    /** Downloads the item with a progress dialog, then hands the local copy to [use]. */
    private fun download(shown: Shown, use: (File) -> Unit) {
        val item = shown.item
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
                var lastPercent = -1
                val file = runInterruptible(Dispatchers.IO) {
                    app.downloads.get(current(shown)) { received, total ->
                        val percent = if (total <= 0) 0 else (received * 100 / total).toInt().coerceAtMost(100)
                        if (percent != lastPercent) {
                            lastPercent = percent
                            runOnUiThread { bar.setProgressCompat(percent, true) }
                        }
                    }
                }
                dialog.dismiss()
                use(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                failed(e)
            } finally {
                dialog.dismiss()
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun open(shown: Shown) {
        if (shown.item.isFolder) {
            if (shown.folders == null) {
                path.addLast(shown.item)
                load()
            } else {
                path.clear()
                path.addAll(shown.folders + shown.item)
                // Closing the search loads the new folder.
                searchItem.collapseActionView()
            }
            return
        }
        searchBox.clearFocus()
        download(shown) { file ->
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(app.downloads.uri(file), app.downloads.mimeType(file))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            start(intent)
        }
    }

    private fun share(shown: Shown) = download(shown) { file ->
        val uri = app.downloads.uri(file)
        val intent = Intent(Intent.ACTION_SEND)
            .setType(app.downloads.mimeType(file))
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri(null, uri)
        start(Intent.createChooser(intent, null))
    }

    private fun saveToPhone(shown: Shown) = download(shown) { file ->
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
        val date = date(item)
        if (item.isFolder) return listOfNotNull(getString(R.string.folder), date).joinToString(" · ")
        val size = if (item.size >= 0) Formatter.formatShortFileSize(this, item.size) else null
        return listOfNotNull(size, date).joinToString(" · ")
    }

    /** The date the list is sorted by, or else when the item last changed. */
    private fun date(item: DriveItem): String? {
        val byCreation = app.sortOrder == SortOrder.CREATED_NEWEST || app.sortOrder == SortOrder.CREATED_OLDEST
        val created = byCreation || item.isFolder
        val text = parseDate(if (created) item.createdAt else item.modifiedAt)
            ?.atZone(ZoneId.systemDefault())
            ?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)) ?: return null
        return if (created) getString(R.string.created_on, text) else text
    }

    /** A row: an item, plus the folders leading to it when it is a search result. */
    private data class Shown(val item: DriveItem, val folders: List<DriveItem>?)

    private inner class Items : RecyclerView.Adapter<Row>() {
        private var items = emptyList<Shown>()

        private var order: SortOrder? = null

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun show(new: List<Shown>) {
            // Redrawing under a finger would lose the tap, so skip it when nothing changed.
            // The order also decides which date a row shows.
            if (new == items && order == app.sortOrder) return
            order = app.sortOrder
            items = new
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) =
            Row(ItemDriveBinding.inflate(layoutInflater, parent, false))

        override fun onBindViewHolder(holder: Row, position: Int) {
            val shown = items[position]
            val item = shown.item
            holder.views.run {
                name.text = item.name
                details.text = listOfNotNull(
                    shown.folders?.joinToString(" / ") { it.name },
                    details(item).takeIf { shown.folders == null || app.sortOrder != SortOrder.NAME_ASC },
                ).joinToString(" · ")
                icon.setImageResource(if (item.isFolder) R.drawable.ic_folder else R.drawable.ic_file)
                root.setOnClickListener { open(shown) }
                more.isVisible = !item.isFolder
                more.contentDescription = getString(R.string.more_for, item.name)
                more.setOnClickListener { anchor ->
                    PopupMenu(this@BrowseActivity, anchor).apply {
                        menu.add(R.string.open).setOnMenuItemClickListener { open(shown); true }
                        menu.add(R.string.save_to_phone).setOnMenuItemClickListener { saveToPhone(shown); true }
                        menu.add(R.string.share).setOnMenuItemClickListener { share(shown); true }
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
