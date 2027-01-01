package dev.cloudsaver.app

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.cloudsaver.app.databinding.ActivityMainBinding
import dev.cloudsaver.app.databinding.ItemUploadBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private lateinit var views: ActivityMainBinding
    private lateinit var signOut: MenuItem
    private var lastInfos = emptyList<WorkInfo>()

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val failures = enqueue(uris)
            if (failures > 0) {
                Toast.makeText(this@MainActivity, getString(R.string.read_failed, failures), Toast.LENGTH_LONG).show()
            }
        }
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        views = ActivityMainBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.root.padForSystemBars()

        signOut = views.toolbar.menu.add(R.string.sign_out)
        signOut.setOnMenuItemClickListener { confirmSignOut(); true }
        views.signIn.setOnClickListener { openSignIn() }
        views.browse.setOnClickListener { startActivity(Intent(this, BrowseActivity::class.java)) }
        views.changeFolder.setOnClickListener {
            FolderPicker(this, ::openSignIn) {
                app.destination = it
                showAccount()
            }.show()
        }
        views.chooseFiles.setOnClickListener { pickFiles.launch(arrayOf("*/*")) }

        WorkManager.getInstance(this).getWorkInfosByTagLiveData(UploadQueue.TAG).observe(this, ::showUploads)

        if (savedInstanceState == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        showAccount()
    }

    private fun openSignIn() = startActivity(Intent(this, SignInActivity::class.java))

    private fun showAccount() {
        lifecycleScope.launch {
            val signedIn = withContext(Dispatchers.IO) { app.drive.hasSessionCookie() }
            views.account.setText(if (signedIn) R.string.signed_in else R.string.signed_out)
            views.signIn.isVisible = !signedIn
            views.actions.isVisible = signedIn
            signOut.isVisible = signedIn
            views.folder.text = app.destination.path
        }
    }

    private fun showUploads(infos: List<WorkInfo>) {
        lastInfos = infos
        val byId = infos.groupBy { info ->
            info.tags.first { it.startsWith(UploadQueue.ID_TAG) }.removePrefix(UploadQueue.ID_TAG)
        }.mapValues { it.value.last() }

        views.uploads.removeAllViews()
        app.queue.items().forEach { item ->
            val info = byId[item.id]
            val stuck = info == null || info.state.isFinished
            val needsSignIn = info?.outputData?.getBoolean(UploadWorker.NEEDS_SIGN_IN, false) == true
            addRow(
                item.name,
                when {
                    needsSignIn -> getString(R.string.needs_sign_in)
                    stuck -> getString(R.string.failed, info?.outputData?.getString(UploadWorker.ERROR) ?: "–")
                    info?.state == WorkInfo.State.RUNNING ->
                        getString(R.string.uploading, info.progress.getInt(UploadWorker.PERCENT, 0))
                    else -> getString(R.string.waiting)
                },
                onRetry = { if (needsSignIn) openSignIn() else app.queue.schedule(item.id) }.takeIf { stuck },
                onRemove = { confirmRemove(item) },
            )
        }
        infos.filter { it.state == WorkInfo.State.SUCCEEDED }.forEach { info ->
            info.outputData.getString(UploadWorker.NAME)?.let { addRow(it, getString(R.string.uploaded), null, null) }
        }
        views.empty.isVisible = views.uploads.childCount == 0
    }

    private fun addRow(name: String, status: String, onRetry: (() -> Unit)?, onRemove: (() -> Unit)?) {
        val row = ItemUploadBinding.inflate(layoutInflater, views.uploads, true)
        row.name.text = name
        row.status.text = status
        row.retry.isVisible = onRetry != null
        row.retry.setOnClickListener { onRetry?.invoke() }
        row.buttons.isVisible = onRemove != null
        row.remove.setOnClickListener { onRemove?.invoke() }
    }

    private fun confirmRemove(item: UploadQueue.Item) {
        MaterialAlertDialogBuilder(this)
            .setMessage(getString(R.string.remove_confirm, item.name))
            .setPositiveButton(R.string.remove) { _, _ ->
                app.queue.remove(item.id)
                // A finished upload does not change when cancelled, so refresh by hand.
                showUploads(lastInfos)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmSignOut() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.sign_out_confirm)
            .setPositiveButton(R.string.sign_out) { _, _ ->
                app.signOut()
                showAccount()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}

/** Android 15 draws apps behind the system bars; keep content clear of them and the keyboard. */
fun View.padForSystemBars() = ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
    val bars = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
    )
    view.updatePadding(bars.left, bars.top, bars.right, bars.bottom)
    WindowInsetsCompat.CONSUMED
}
