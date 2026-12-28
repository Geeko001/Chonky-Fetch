package com.dm.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Durable intent store so a tap on Fetch survives swipe-away, process death and reboot. */
object PendingTransfers {
    private const val STORE = "pending_transfers"
    private const val KEY_ADDS = "adds"
    private const val KEY_LIMIT = "paused_by_limit"

    fun saveAdd(context: Context, url: String, name: String) {
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        val list = pendingAdds(context).toMutableList()
        list += url to name
        prefs.edit().putString(KEY_ADDS, JSONArray().apply {
            list.forEach { (u, n) -> put(JSONObject().put("url", u).put("name", n)) }
        }.toString()).commit()
    }

    fun pendingAdds(context: Context): List<Pair<String, String>> = try {
        val raw = context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getString(KEY_ADDS, "[]").orEmpty()
        val arr = JSONArray(raw)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            o.safeString("url") to o.safeString("name")
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun clearAdds(context: Context) {
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().remove(KEY_ADDS).apply()
    }

    fun removeAdds(context: Context, processed: List<Pair<String, String>>) {
        val remaining = pendingAdds(context).toMutableList()
        for (item in processed) remaining.remove(item)
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        if (remaining.isEmpty()) prefs.edit().remove(KEY_ADDS).apply()
        else prefs.edit().putString(KEY_ADDS, JSONArray().apply {
            remaining.forEach { (u, n) -> put(JSONObject().put("url", u).put("name", n)) }
        }.toString()).apply()
    }

    fun markPausedByLimit(context: Context, id: String, reason: String) {
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        val map = pausedByLimit(context).toMutableMap()
        map[id] = reason
        prefs.edit().putString(KEY_LIMIT, JSONObject(map).toString()).commit()
    }

    fun clearPausedByLimit(context: Context, id: String) {
        val prefs = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        val map = pausedByLimit(context).toMutableMap()
        map.remove(id)
        prefs.edit().putString(KEY_LIMIT, JSONObject(map).toString()).apply()
    }

    fun pausedByLimit(context: Context): Map<String, String> = try {
        val raw = context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getString(KEY_LIMIT, "{}").orEmpty()
        val obj = JSONObject(raw)
        obj.keys().asSequence().associate { key -> key to obj.optString(key) }
    } catch (_: Exception) {
        emptyMap()
    }
}

/** Reschedules pending transfers after dataSync timeout, OEM kill, reboot or network change. */
class ResumeWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = try {
        val context = applicationContext
        val channelId = "chonkyfetch_resume"
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(channelId) == null) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "Transfer recovery", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification: Notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText("Picking up waiting downloads")
            .setOngoing(true)
            .build()
        setForeground(androidx.work.ForegroundInfo(91, notification))
        val intent = Intent(context, DownloadService::class.java).setAction("RESUME_PENDING")
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
        else context.startService(intent)
        Result.success()
    } catch (_: Exception) {
        Result.retry()
    }
}

object TransferScheduler {
    private const val WORK_NAME = "chonkyfetch_resume"

    fun enqueue(context: Context, wifiOnly: Boolean, delaySeconds: Long = 20L) {
        val networkType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .setRequiresBatteryNotLow(false)
            .build()
        val request = OneTimeWorkRequestBuilder<ResumeWorker>()
            .setConstraints(constraints)
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setInputData(workDataOf("wifi_only" to wifiOnly))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }
}
