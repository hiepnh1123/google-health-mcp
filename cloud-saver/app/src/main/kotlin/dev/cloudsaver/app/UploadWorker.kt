package dev.cloudsaver.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.cloudsaver.core.SignInRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.io.IOException

class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = context.app

    override suspend fun doWork(): Result {
        val item = app.queue.item(inputData.getString(ID).orEmpty()) ?: return Result.success()
        val notificationId = item.id.hashCode()
        try {
            setForeground(foregroundInfo(item.name, notificationId))
        } catch (e: IllegalStateException) {
            // Not allowed when started from the background; the upload still runs.
            logFailure(TAG, "Uploading without a foreground service", e)
        }
        return try {
            // Interruptible, so cancelling the work aborts the transfer as well.
            runInterruptible(Dispatchers.IO) {
                var shown = -1
                val session = app.drive.openSession()
                val onProgress = { sent: Long, total: Long ->
                    val percent = if (total == 0L) 100 else (sent * 100 / total).toInt()
                    if (percent != shown) {
                        shown = percent
                        setProgressAsync(workDataOf(PERCENT to percent))
                    }
                }
                if (item.toPhotos) {
                    app.drive.uploadPhoto(session, item.file, item.name, item.modifiedAt, onProgress)
                } else {
                    app.drive.upload(session, item.folderId, item.file, item.name, item.mimeType, item.modifiedAt, onProgress)
                }
            }
            item.delete()
            notify(notificationId, item.name, app.getString(if (item.toPhotos) R.string.uploaded_photo else R.string.uploaded), MainActivity::class.java)
            Result.success(workDataOf(NAME to item.name, TO_PHOTOS to item.toPhotos))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SignInRequiredException) {
            logFailure(TAG, "Sign-in required", e)
            notify(SIGN_IN_NOTIFICATION, app.getString(R.string.needs_sign_in), item.name, SignInActivity::class.java)
            Result.failure(workDataOf(NEEDS_SIGN_IN to true))
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            logFailure(TAG, "Will retry", e)
            if (runAttemptCount < MAX_RETRIES) Result.retry() else failed(item, notificationId, e)
        } catch (e: Exception) {
            logFailure(TAG, "Upload failed", e)
            failed(item, notificationId, e)
        }
    }

    private fun failed(item: UploadQueue.Item, notificationId: Int, e: Exception): Result {
        val reason = e.message ?: e.javaClass.simpleName
        notify(notificationId, item.name, app.getString(R.string.failed, reason), MainActivity::class.java)
        return Result.failure(workDataOf(ERROR to reason.take(300)))
    }

    private fun foregroundInfo(name: String, id: Int): ForegroundInfo {
        val notification = builder(name, app.getString(R.string.channel), MainActivity::class.java)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .build()
        // Ids differ from the result's, which must outlive the foreground service.
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(id + 1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(id + 1, notification)
        }
    }

    private fun builder(title: String, text: String, target: Class<*>) =
        NotificationCompat.Builder(app, App.CHANNEL)
            .setSmallIcon(R.drawable.ic_cloud_up)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setAutoCancel(true)
            // A locked phone shows that there is an upload, not the name of the file.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(app, App.CHANNEL)
                    .setSmallIcon(R.drawable.ic_cloud_up)
                    .setContentTitle(app.getString(R.string.channel))
                    .build(),
            )
            .setContentIntent(
                PendingIntent.getActivity(app, 0, Intent(app, target), PendingIntent.FLAG_IMMUTABLE),
            )

    @SuppressLint("MissingPermission")
    private fun notify(id: Int, title: String, text: String, target: Class<*>) {
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (allowed) NotificationManagerCompat.from(app).notify(id, builder(title, text, target).build())
    }

    companion object {
        const val ID = "id"
        const val NAME = "name"
        const val TO_PHOTOS = "toPhotos"
        const val PERCENT = "percent"
        const val ERROR = "error"
        const val NEEDS_SIGN_IN = "needsSignIn"
        const val SIGN_IN_NOTIFICATION = 1
        private const val MAX_RETRIES = 8
        private const val TAG = "UploadWorker"
    }
}
