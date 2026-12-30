package dev.cloudsaver.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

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
            val failures = enqueue(uris)
            if (failures > 0) toast(getString(R.string.read_failed, failures))
            if (failures < uris.size) {
                toast(getString(R.string.queued, uris.size - failures))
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

/** Queues [uris] for the chosen folder and returns how many could not be read. */
suspend fun AppCompatActivity.enqueue(uris: List<Uri>): Int = withContext(Dispatchers.IO) {
    val destination = app.destination
    uris.count { uri ->
        try {
            app.queue.add(uri, destination)
            false
        } catch (e: IOException) {
            android.util.Log.w("Enqueue", "Cannot read a file", e)
            true
        }
    }
}
