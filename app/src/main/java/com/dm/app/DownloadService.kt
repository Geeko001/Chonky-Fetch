package com.dm.app

import android.app.*
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Runs native transfers while Android permits a dataSync foreground service. */
class DownloadService : Service() {
    private val channel = "dm_downloads"
    private val pending = AtomicInteger(0)
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val commandExecutor = Executors.newSingleThreadExecutor()
    private val publicationExecutor = Executors.newSingleThreadExecutor()
    private val publishing = ConcurrentHashMap.newKeySet<String>()
    private val transferLocks = ConcurrentHashMap<String, Any>()
    private val nativeReady = AtomicBoolean(false)
    private val shutdownQueued = AtomicBoolean(false)
    private val idleStopRequested = AtomicBoolean(false)
    private val tick = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 1000) } }
    override fun onCreate() {
        super.onCreate()
        createChannel()
        commandExecutor.execute {
            try {
                val result = NativeEngine.init(filesDir.absolutePath)
                if (result == "ok") nativeReady.set(true)
                else getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", result).apply()
            } catch (e: Exception) {
                getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", e.message ?: "Transfer engine could not initialize").apply()
            } finally {
                handler.post { refresh() }
            }
        }
        handler.post(tick)
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        idleStopRequested.set(false)
        startForeground(12, notification("Managing transfers", 0))
        when (intent?.action) {
            "ADD" -> {
                val url = intent.getStringExtra("url").orEmpty()
                val requestedName = intent.getStringExtra("name").orEmpty()
                runCommand { addTransfer(url, requestedName) }
            }
            "PAUSE" -> runCommand { NativeEngine.pause(intent.getStringExtra("id").orEmpty()) }
            "RESUME" -> runCommand {
                val id = intent.getStringExtra("id").orEmpty()
                retryPublication(id)
                NativeEngine.resume(id)
            }
            "CANCEL" -> runCommand { cancelTransfer(intent.getStringExtra("id").orEmpty()) }
            "CLEAR" -> runCommand { clearFinishedSafely() }
            "RESET" -> { getSharedPreferences("prefs", MODE_PRIVATE).edit().clear().apply() }
        }
        refresh()
        return START_STICKY
    }
    private fun addTransfer(url: String, name: String) {
        try {
            val source = SourceAdapterRegistry.resolve(url)
            if (source is SourceDecision.UnsupportedPage) {
                getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", source.message).apply()
                return
            }
            if (source is SourceDecision.InvalidUrl) {
                getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", source.message).apply()
                return
            }
            val direct = source as SourceDecision.DirectHttp
            val settings = getSharedPreferences("prefs", MODE_PRIVATE)
            val available = StatFs(filesDir.absolutePath).availableBytes
            val probe = JSONObject(NativeEngine.probe(direct.url))
            val size = probe.optLong("size")
            if (!probe.optBoolean("ok")) getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", probe.optString("error")).apply()
            else if (size > 0 && available < size + 16L * 1024 * 1024) getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", "Not enough free app storage for this download").apply()
            else {
                val finalUrl = probe.optString("final_url", direct.url)
                val fallbackName = Uri.parse(finalUrl).lastPathSegment?.takeIf { it.isNotBlank() } ?: "download"
                val naming = chooseDownloadName(
                    name,
                    probe.optString("filename"),
                    fallbackName,
                    probe.optString("content_type"),
                )
                val resolvedName = safeDisplayName(naming.name)
                val created = JSONObject(NativeEngine.create(direct.url, resolvedName, settings.getInt("workers", 4), settings.getBoolean("resumable", true)))
                if (created.optBoolean("ok")) NativeEngine.start(created.getString("id"))
                else getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", created.optString("error")).apply()
            }
        } catch (e: Exception) { getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", e.message ?: "Download could not be created").apply() }
    }
    private fun runCommand(command: () -> Unit) {
        pending.incrementAndGet()
        try {
            commandExecutor.execute {
                try { command() }
                catch (e: Exception) { getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", e.message ?: "Transfer command failed").apply() }
                finally { pending.decrementAndGet(); handler.post { refresh() } }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            pending.decrementAndGet()
            getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", "Download service is shutting down").apply()
        }
    }
    private fun cancelTransfer(id: String) {
        synchronized(transferLock(id)) {
            val all = JSONArray(NativeEngine.list())
            for (i in 0 until all.length()) {
                val item = all.getJSONObject(i)
                if (item.optString("id") == id && item.optString("status") == "completed") {
                    getSharedPreferences("events", MODE_PRIVATE).edit()
                        .putString("error", "Transfer is complete; use Clear after publication instead")
                        .apply()
                    return
                }
            }
            NativeEngine.cancel(id)
        }
    }
    private fun transferLock(id: String): Any = transferLocks.computeIfAbsent(id) { Any() }
    private fun retryPublication(id: String) {
        synchronized(transferLock(id)) {
            getSharedPreferences("published", MODE_PRIVATE).edit()
                .remove("attempts_$id").remove("retry_$id").remove("error_$id").apply()
        }
    }
    private fun clearFinishedSafely() {
        val all = JSONArray(NativeEngine.list())
        val prefs = getSharedPreferences("published", MODE_PRIVATE)
        val completedIds = mutableListOf<String>()
        for (i in 0 until all.length()) {
            val item = all.getJSONObject(i)
            if (item.optString("status") == "completed") {
                val id = item.optString("id")
                if (!prefs.getBoolean("done_$id", false) || publishing.contains(id)) {
                    getSharedPreferences("events", MODE_PRIVATE).edit()
                        .putString("error", "Wait for completed files to finish publishing before clearing")
                        .apply()
                    return
                }
                completedIds.add(id)
            }
        }
        NativeEngine.clearFinished()
        val edit = prefs.edit()
        completedIds.forEach { id -> edit.remove("done_$id").remove("uri_$id").remove("retry_$id").remove("attempts_$id").remove("error_$id") }
        edit.apply()
    }
    private fun refresh() {
        if (!nativeReady.get()) return
        try {
            val all = JSONArray(NativeEngine.list()); var active = 0; var total = 0L; var done = 0L
            var keepsServiceAlive = false
            for (i in 0 until all.length()) {
                val x = all.getJSONObject(i)
                val status = x.optString("status")
                if (status == "downloading") { active++; total += x.optLong("total"); done += x.optLong("downloaded") }
                if (status == "queued") keepsServiceAlive = true
                if (status == "completed") publish(x)
            }
            val publicationPending = publishing.isNotEmpty() || hasPublicationRetry()
            if (active > 0 || pending.get() > 0 || publicationPending || keepsServiceAlive) startForeground(12, notification(if(active>0)"$active active transfer${if(active==1) "" else "s"}" else if (publicationPending) "Publishing completed downloads" else "Preparing transfer", if(total>0)(done*100/total).toInt() else 0))
            else { idleStopRequested.set(true); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        } catch (_: Exception) { }
    }
    private fun hasPublicationRetry(): Boolean = getSharedPreferences("published", MODE_PRIVATE)
        .all.keys.any { it.startsWith("retry_") }
    private fun safeDisplayName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim()
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") "download" else cleaned
    }
    private fun publish(item: JSONObject) {
        val id = item.optString("id")
        val prefs = getSharedPreferences("published", MODE_PRIVATE)
        if (id.isBlank() || prefs.getBoolean("done_$id", false) || prefs.getInt("attempts_$id", 0) >= 5 || !publishing.add(id)) return
        val retryAfter = prefs.getLong("retry_$id", 0L)
        if (SystemClock.elapsedRealtime() < retryAfter) { publishing.remove(id); return }
        publicationExecutor.execute {
            try {
                synchronized(transferLock(id)) {
                    val current = JSONArray(NativeEngine.list())
                    val stillCompleted = (0 until current.length()).any { index ->
                        val transfer = current.getJSONObject(index)
                        transfer.optString("id") == id && transfer.optString("status") == "completed"
                    }
                    if (stillCompleted) publishCompleted(item, prefs, id)
                }
                prefs.edit().remove("retry_$id").remove("attempts_$id").remove("error_$id").commit()
            } catch (e: Exception) {
                val attempts = prefs.getInt("attempts_$id", 0) + 1
                val message = e.message ?: "Could not publish completed download"
                val edit = prefs.edit()
                    .putInt("attempts_$id", attempts)
                    .putString("error_$id", message)
                if (attempts < 5) {
                    val delay = 30_000L * (1L shl (attempts - 1).coerceAtMost(4))
                    edit.putLong("retry_$id", SystemClock.elapsedRealtime() + delay)
                } else {
                    edit.remove("retry_$id")
                }
                edit.commit()
                getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", message).apply()
            } finally {
                publishing.remove(id)
            }
        }
    }
    private fun publishCompleted(item: JSONObject, prefs: android.content.SharedPreferences, id: String) {
        val source = File(filesDir, "$id/payload.part")
        if (!source.isFile) throw IOException("Completed download payload is missing")
        val knownTotal = item.optLong("total", -1L)
        val expectedSize = if (knownTotal > 0L) knownTotal else item.optLong("downloaded", -1L)
        val sourceSize = source.length()
        if (expectedSize >= 0 && sourceSize != expectedSize) throw IOException("Completed file size does not match transfer size")
        val displayName = safeDisplayName(item.optString("name", "download"))
        val storedType = normalizeContentType(item.optString("content_type"))
        val mimeType = if (isGenericContentType(storedType)) {
            URLConnection.guessContentTypeFromName(displayName) ?: "application/octet-stream"
        } else storedType
        if (Build.VERSION.SDK_INT < 29) {
            publishLegacy(source, displayName, mimeType, expectedSize, prefs, id)
            return
        }
        val savedUri = prefs.getString("uri_$id", null)?.let(Uri::parse)
        val uri = savedUri ?: run {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val createdUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Android could not create a Downloads entry")
            if (!prefs.edit().putString("uri_$id", createdUri.toString()).commit()) {
                contentResolver.delete(createdUri, null, null)
                throw IOException("Could not save the Downloads entry for retry")
            }
            createdUri
        }

        try {
            var copied = 0L
            val output = contentResolver.openOutputStream(uri, "wt")
                ?: throw IOException("Android could not open the Downloads entry")
            output.use { out ->
                source.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        copied += count
                    }
                }
            }
            if (copied != sourceSize || source.length() != sourceSize || (expectedSize >= 0 && copied != expectedSize)) {
                throw IOException("Published file size verification failed")
            }
            val storedSize = contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val column = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (column >= 0 && !cursor.isNull(column)) cursor.getLong(column) else -1L
                } else -1L
            } ?: -1L
            if (storedSize >= 0 && storedSize != copied) throw IOException("Android Downloads size verification failed")
            val finalize = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            if (contentResolver.update(uri, finalize, null, null) <= 0) throw IOException("Could not finalize the Downloads entry")
            if (!prefs.edit().putBoolean("done_$id", true).commit()) throw IOException("Could not save publication state")
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            prefs.edit().remove("uri_$id").commit()
            throw e
        }
    }
    @Suppress("DEPRECATION")
    private fun publishLegacy(source: File, displayName: String, mimeType: String, expectedSize: Long, prefs: android.content.SharedPreferences, id: String) {
        if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            throw IOException("Storage permission is required to publish files on Android 9 and earlier")
        }
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not access the Downloads directory")
        val safeName = safeDisplayName(displayName)
        val savedDestination = prefs.getString("uri_$id", null)?.let(Uri::parse)?.path?.let(::File)
        var destination = savedDestination ?: nextLegacyDestination(directory, safeName)
        if (destination.parentFile?.canonicalFile != directory.canonicalFile) throw IOException("Invalid Downloads destination")
        if (destination.isFile) {
            if (sameFileContents(source, destination)) {
                android.media.MediaScannerConnection.scanFile(this, arrayOf(destination.absolutePath), arrayOf(mimeType), null)
                if (!prefs.edit().putBoolean("done_$id", true).commit()) throw IOException("Could not save publication state")
                return
            }
            if (savedDestination != null) destination = nextLegacyDestination(directory, safeName)
        }
        if (savedDestination == null || destination != savedDestination) {
            if (!prefs.edit().putString("uri_$id", Uri.fromFile(destination).toString()).commit()) {
                throw IOException("Could not save the Downloads destination for retry")
            }
        }
        val temporary = File(directory, ".${destination.name}.$id.part")
        try {
            var copied = 0L
            FileOutputStream(temporary, false).use { output ->
                source.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        copied += count
                    }
                }
                output.fd.sync()
            }
            if (copied != source.length() || (expectedSize >= 0 && copied != expectedSize)) {
                throw IOException("Published file size verification failed")
            }
            if (!temporary.renameTo(destination)) throw IOException("Could not finalize the Downloads file")
            android.media.MediaScannerConnection.scanFile(this, arrayOf(destination.absolutePath), arrayOf(mimeType), null)
            if (!prefs.edit().putBoolean("done_$id", true).commit()) throw IOException("Could not save publication state")
        } catch (e: Exception) {
            temporary.delete()
            throw e
        }
    }
    private fun nextLegacyDestination(directory: File, safeName: String): File {
        var candidate = File(directory, safeName)
        var suffix = 1
        val dot = safeName.lastIndexOf('.').takeIf { it > 0 } ?: safeName.length
        val stem = safeName.substring(0, dot)
        val extension = safeName.substring(dot)
        while (candidate.exists()) candidate = File(directory, "$stem ($suffix)$extension").also { suffix++ }
        return candidate
    }
    private fun sameFileContents(first: File, second: File): Boolean {
        if (!first.isFile || !second.isFile || first.length() != second.length()) return false
        first.inputStream().use { left ->
            second.inputStream().use { right ->
                val leftBuffer = ByteArray(64 * 1024)
                val rightBuffer = ByteArray(64 * 1024)
                while (true) {
                    val leftCount = left.read(leftBuffer)
                    val rightCount = right.read(rightBuffer)
                    if (leftCount != rightCount) return false
                    if (leftCount < 0) return true
                    for (index in 0 until leftCount) if (leftBuffer[index] != rightBuffer[index]) return false
                }
            }
        }
    }
    private fun createChannel() { if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(channel,"Downloads",NotificationManager.IMPORTANCE_LOW)) }
    private fun notification(text:String,progress:Int):Notification {
        val intent=packageManager.getLaunchIntentForPackage(packageName)
        val pending=PendingIntent.getActivity(this,0,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this,channel).setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle(getString(R.string.app_name)).setContentText(text).setContentIntent(pending).setOngoing(true).setProgress(100,progress,false).build()
    }
    override fun onTaskRemoved(rootIntent: Intent?) { super.onTaskRemoved(rootIntent) }
    private fun queueEngineShutdown() {
        if (!shutdownQueued.compareAndSet(false, true)) return
        try {
            commandExecutor.execute { NativeEngine.shutdown() }
        } catch (_: java.util.concurrent.RejectedExecutionException) { }
        commandExecutor.shutdown()
    }
    override fun onTimeout(startId: Int, fgsType: Int) { queueEngineShutdown(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId) }
    override fun onDestroy() {
        handler.removeCallbacks(tick)
        if (!idleStopRequested.get()) queueEngineShutdown() else commandExecutor.shutdown()
        publicationExecutor.shutdown()
        super.onDestroy()
    }
}
