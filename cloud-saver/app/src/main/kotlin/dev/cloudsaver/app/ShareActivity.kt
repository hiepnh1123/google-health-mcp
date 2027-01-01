package dev.cloudsaver.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.resume

/** Receives files from the Android share sheet and puts them in the upload queue. */
class ShareActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_share)

        val uris = sharedUris(intent)
        if (uris.isEmpty()) {
            toast(getString(R.string.nothing_shared))
            finish()
            return
        }
        // The right to read the files lasts as long as this screen, so it stays until all are copied.
        lifecycleScope.launch {
            // The second entry in the share sheet, for photos only.
            val toPhotos = intent.component?.className?.endsWith(".SharePhotos") == true
            val queued = if (toPhotos) enqueue(uris, Destination.PHOTOS, app.removeLocation) else enqueue(uris, app.destination)
            if (queued > 0) {
                toast(getString(if (toPhotos) R.string.queued_photos else R.string.queued, queued))
                val signedIn = withContext(Dispatchers.IO) { app.drive.hasSessionCookie() }
                if (!signedIn) startActivity(Intent(this@ShareActivity, SignInActivity::class.java))
            }
            finish()
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun sharedUris(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND ->
            listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> emptyList()
    }
}

/** Queues [uris], tells the user about those left out, and returns how many were queued. */
suspend fun AppCompatActivity.enqueue(
    uris: List<Uri>,
    destination: Destination,
    removeLocation: Boolean = false,
): Int {
    var unreadable = 0
    var located = 0
    withContext(Dispatchers.IO) {
        uris.forEach { uri ->
            try {
                app.queue.add(uri, destination, removeLocation)
            } catch (e: LocationNotRemovedException) {
                logFailure("Enqueue", "Photo left out", e)
                located++
            } catch (e: IOException) {
                logFailure("Enqueue", "Cannot read a file", e)
                unreadable++
            }
        }
    }
    val problems = listOfNotNull(
        if (unreadable > 0) getString(R.string.read_failed, unreadable) else null,
        if (located > 0) getString(R.string.location_failed, located) else null,
    )
    // A dialog, as this must not go unnoticed; the share screen waits for it to close.
    if (problems.isNotEmpty()) {
        suspendCancellableCoroutine { waiting ->
            val dialog = MaterialAlertDialogBuilder(this)
                .setMessage(problems.joinToString("\n\n"))
                .setPositiveButton(R.string.close, null)
                .setOnDismissListener { if (waiting.isActive) waiting.resume(Unit) }
                .show()
            waiting.invokeOnCancellation { dialog.dismiss() }
        }
    }
    return uris.size - unreadable - located
}
