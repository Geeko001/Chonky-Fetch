package com.dm.app

import android.app.NotificationChannel
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.StatFs
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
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

/** Where a finished file goes. Default = plain Android Downloads via MediaStore. */
private sealed class DownloadLocation {
    object Default : DownloadLocation()
    data class Custom(val treeUri: Uri, val displayName: String) : DownloadLocation()
}

/** Runs native transfers while Android permits a dataSync foreground service. */
class DownloadService : Service() {
    private val channel = "dm_downloads"
    private val completeChannel = "dm_complete"
    private val foregroundId = 12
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
        createChannels()
        commandExecutor.execute {
            try {
                val result = NativeEngine.init(filesDir.absolutePath)
                if (result == "ok") nativeReady.set(true)
                else setEvent("error", result)
            } catch (e: Exception) {
                setEvent("error", e.message ?: "Transfer engine could not initialize")
            } finally {
                handler.post { refresh() }
            }
        }
        handler.post(tick)
        runCommand {
            val location = currentLocation()
            if (location is DownloadLocation.Custom && !hasTreeWritePermission(location.treeUri)) {
                setEvent("need_location_repick", "Chonku lost access to ${location.displayName}. Pick a folder again in Settings, then Retry.")
            }
            recoverPendingTransfers()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        idleStopRequested.set(false)
        startTypedForeground("Managing transfers", 0)
        when (intent?.action) {
            "ADD" -> {
                val url = intent.getStringExtra("url").orEmpty()
                val requestedName = intent.getStringExtra("name").orEmpty()
                PendingTransfers.saveAdd(this, url, requestedName)
                runCommand { drainPendingAdds() }
            }
            "PAUSE" -> runCommand {
                val id = intent.getStringExtra("id").orEmpty()
                NativeEngine.pause(id)
                PendingTransfers.clearPausedByLimit(this, id)
            }
            "RESUME" -> runCommand {
                val id = intent.getStringExtra("id").orEmpty()
                retryPublication(id)
                PendingTransfers.clearPausedByLimit(this, id)
                NativeEngine.resume(id)
            }
            "PUBLISH_RETRY" -> runCommand {
                val id = intent.getStringExtra("id").orEmpty()
                retryPublication(id)
                refresh()
            }
            "CANCEL" -> runCommand { cancelTransfer(intent.getStringExtra("id").orEmpty()) }
            "CLEAR" -> runCommand { clearFinishedSafely() }
            "CLEAR_ALL" -> runCommand {
                clearLocalHistory(intent?.getBooleanExtra("delete_files", false) == true)
            }
            "RESET" -> {
                getSharedPreferences("prefs", MODE_PRIVATE).edit().clear().apply()
                TransferScheduler.cancel(this)
            }
            "RESUME_PENDING", "SYNC" -> runCommand { recoverPendingTransfers() }
        }
        refresh()
        return START_STICKY
    }

    private fun settings(): android.content.SharedPreferences = getSharedPreferences("prefs", MODE_PRIVATE)

    private fun currentLocation(): DownloadLocation {
        val prefs = settings()
        if (prefs.getString("location_mode", "default") != "custom") return DownloadLocation.Default
        val raw = prefs.getString("location_tree_uri", null).orBlankOrNull() ?: return DownloadLocation.Default
        val treeUri = try { Uri.parse(raw) } catch (_: Exception) { return DownloadLocation.Default }
        val label = prefs.getString("location_display_name", null)?.takeIf { it.isNotBlank() } ?: "Chosen folder"
        return DownloadLocation.Custom(treeUri, label)
    }

    private fun String?.orBlankOrNull(): String? = this?.takeIf { it.isNotBlank() }

    /** SAF tree permission must survive reboot; on loss, retry is refused with a clear reason. */
    private fun hasTreeWritePermission(treeUri: Uri): Boolean = try {
        contentResolver.persistedUriPermissions.any { it.uri == treeUri && it.isWritePermission }
    } catch (_: Exception) {
        false
    }

    private fun wifiOnly(): Boolean = settings().getBoolean("wifi_only", true)

    private fun isMetered(): Boolean = try {
        val manager = getSystemService(ConnectivityManager::class.java)
        manager.isActiveNetworkMetered
    } catch (_: Exception) {
        true // fail closed: never spend unapproved mobile data
    }

    /** M3: auto-resume never burns prepaid mobile data unless Wi-Fi-only is off. */
    private fun canAutoResume(): Boolean = !wifiOnly() || !isMetered()

    private fun recoverPendingTransfers() {
        drainPendingAdds()
        resumeInterruptedIfAllowed()
    }

    private fun drainPendingAdds() {
        val snapshot = PendingTransfers.pendingAdds(this)
        if (snapshot.isEmpty()) return
        for ((url, name) in snapshot) addTransfer(url, name)
        PendingTransfers.removeAdds(this, snapshot)
    }

    private fun resumeInterruptedIfAllowed() {
        val all = JSONArray(NativeEngine.list())
        var waiting = 0
        for (i in 0 until all.length()) {
            val item = all.getJSONObject(i)
            if (item.optString("status") == "interrupted" || PendingTransfers.pausedByLimit(this).containsKey(item.optString("id"))) {
                if (canAutoResume()) {
                    val id = item.optString("id")
                    PendingTransfers.clearPausedByLimit(this, id)
                    NativeEngine.resume(id)
                } else waiting++
            }
        }
        if (waiting > 0) setEvent("metered_waiting", "$waiting waiting download(s) will resume on Wi-Fi.")
    }

    private fun addTransfer(url: String, name: String) {
        try {
            val source = SourceAdapterRegistry.resolve(url)
            if (source is SourceDecision.UnsupportedPage) {
                setEvent("error", source.message); return
            }
            if (source is SourceDecision.InvalidUrl) {
                setEvent("error", source.message); return
            }
            val direct = source as SourceDecision.DirectHttp
            val settings = getSharedPreferences("prefs", MODE_PRIVATE)
            val available = StatFs(filesDir.absolutePath).availableBytes
            val probe = JSONObject(NativeEngine.probe(direct.url))
            val size = probe.optLong("size")
            if (!probe.optBoolean("ok")) {
                setEvent("error", probe.safeString("error", "Chonku could not check that link."))
            } else if (size > 0 && available < size + 16L * 1024 * 1024) {
                setEvent("error", "Not enough free space on your phone for this file.")
            } else {
                val finalUrl = probe.safeString("final_url", direct.url)
                if (!finalUrl.startsWith("https://", ignoreCase = true)) {
                    setEvent("error", "That link redirected to an insecure address. Chonku only fetches https:// files.")
                    return
                }
                val fallbackName = Uri.parse(finalUrl).lastPathSegment?.takeIf { it.isNotBlank() } ?: "chonky-download"
                val naming = chooseDownloadName(
                    name,
                    probe.safeString("filename"),
                    fallbackName,
                    probe.safeString("content_type"),
                )
                val resolvedName = safeDisplayName(naming.name)
                val created = JSONObject(NativeEngine.create(direct.url, resolvedName, settings.getInt("workers", 4), settings.getBoolean("resumable", true)))
                if (created.optBoolean("ok")) {
                    val id = created.safeString("id")
                    if (id.isBlank()) {
                        setEvent("error", "The transfer engine did not return a download id. Try again.")
                        return
                    }
                    getSharedPreferences("published", MODE_PRIVATE).edit()
                        .putLong("started_at_$id", System.currentTimeMillis())
                        .putString("name_$id", resolvedName)
                        .apply()
                    val started = NativeEngine.start(id)
                    if (started != "ok") {
                        setEvent("error", "Chonku could not start $resolvedName. Tap Retry or try again.")
                    } else {
                        setEvent("fetch_started", resolvedName)
                    }
                } else setEvent("error", created.safeString("error", "Chonku could not create that transfer."))
            }
        } catch (e: Exception) {
            setEvent("error", e.message ?: "Could not start this download.")
        }
    }

    private fun runCommand(command: () -> Unit) {
        pending.incrementAndGet()
        try {
            commandExecutor.execute {
                try { command() }
                catch (e: Exception) { setEvent("error", e.message ?: "Transfer command failed") }
                finally { pending.decrementAndGet(); handler.post { refresh() } }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            pending.decrementAndGet()
            setEvent("error", "Download service is restarting. Try again in a moment.")
            TransferScheduler.enqueue(this, wifiOnly(), delaySeconds = 5L)
        }
    }

    private fun cancelTransfer(id: String) {
        synchronized(transferLock(id)) {
            val all = JSONArray(NativeEngine.list())
            for (i in 0 until all.length()) {
                val item = all.getJSONObject(i)
                if (item.optString("id") == id && item.optString("status") == "completed") {
                    setEvent("error", "This file is finished. Use Clear once it has been saved to Downloads.")
                    return
                }
            }
            NativeEngine.cancel(id)
            PendingTransfers.clearPausedByLimit(this, id)
        }
    }

    private fun transferLock(id: String): Any = transferLocks.computeIfAbsent(id) { Any() }

    /** M2: user-triggered retry clears the failure record; no permanent give-up is shown as Done. */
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
                    setEvent("error", "Wait for completed files to finish publishing before clearing.")
                    return
                }
                completedIds.add(id)
            }
        }
        NativeEngine.clearFinished()
        val edit = prefs.edit()
        completedIds.forEach { id -> removeRecordKeys(edit, id) }
        edit.apply()
        completedIds.forEach { PendingTransfers.clearPausedByLimit(this, it) }
    }

    private fun removeRecordKeys(edit: android.content.SharedPreferences.Editor, id: String) {
        edit.remove("done_$id").remove("uri_$id").remove("legacy_path_$id")
            .remove("retry_$id").remove("attempts_$id").remove("error_$id")
            .remove("name_$id").remove("size_$id").remove("finished_at_$id")
            .remove("started_at_$id").remove("location_label_$id")
    }

    /** Settings "Clear download history / local data": removes local records, files only if asked. */
    private fun clearLocalHistory(deleteFiles: Boolean) {
        val prefs = getSharedPreferences("published", MODE_PRIVATE)
        if (deleteFiles) {
            for (key in prefs.all.keys.filter { it.startsWith("uri_") }) {
                val id = key.removePrefix("uri_")
                if (prefs.getBoolean("done_$id", false)) {
                    val raw = prefs.getString(key, null).orEmpty()
                    tryDeletePublishedFile(raw, prefs.getString("legacy_path_$id", null))
                }
            }
        }
        NativeEngine.clearFinished()
        prefs.edit().clear().apply()
        getSharedPreferences("events", MODE_PRIVATE).edit().clear().apply()
        getSharedPreferences("pending_transfers", MODE_PRIVATE).edit().clear().apply()
        getSystemService(android.app.NotificationManager::class.java).cancelAll()
        TransferScheduler.cancel(this)
    }

    private fun tryDeletePublishedFile(uriString: String, legacyPath: String?) {
        if (uriString.isBlank()) return
        try {
            val uri = Uri.parse(uriString)
            if (uri.scheme == "content") {
                val authority = uri.authority
                if (authority == "com.android.externalstorage.documents" || authority == "com.android.providers.downloads.documents") {
                    try {
                        if (DocumentsContract.isDocumentUri(this, uri) && DocumentsContract.deleteDocument(contentResolver, uri)) return
                    } catch (_: Exception) { }
                }
                if (uri.authority == "$packageName.fileprovider") {
                    legacyPath?.let { File(it).delete() }
                } else {
                    contentResolver.delete(uri, null, null)
                }
            } else if (uri.scheme == "file") {
                legacyPath?.let { File(it).delete() }
            }
        } catch (_: Exception) { }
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
                if (status == "failed" || status == "interrupted") {
                    val reason = x.safeString("error")
                    if (reason.isNotBlank()) setEvent("error", reason)
                }
            }
            val publicationPending = publishing.isNotEmpty() || hasPublicationRetry()
            val pendingAdds = PendingTransfers.pendingAdds(this).isNotEmpty()
            if (active > 0 || pending.get() > 0 || publicationPending || keepsServiceAlive || pendingAdds) {
                startTypedForeground(
                    if (active > 0) "$active active transfer${if (active == 1) "" else "s"}"
                    else if (publicationPending) "Saving completed files"
                    else "Preparing transfer",
                    if (total > 0) (done * 100 / total).toInt() else 0,
                )
            } else {
                idleStopRequested.set(true)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        } catch (e: Exception) {
            setEvent("error", e.message ?: "Chonku hit a problem reading transfer state.")
        }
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
        if (id.isBlank() || prefs.getBoolean("done_$id", false) || !publishing.add(id)) return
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
                val message = e.message ?: "Could not save this file to Downloads"
                val edit = prefs.edit().putInt("attempts_$id", attempts).putString("error_$id", message)
                if (attempts < 5) {
                    val delay = 30_000L * (1L shl (attempts - 1).coerceAtMost(4))
                    edit.putLong("retry_$id", SystemClock.elapsedRealtime() + delay)
                } else {
                    // M2: terminal Failed with a user-triggered Retry; never show green Done.
                    edit.remove("retry_$id")
                }
                edit.commit()
                setEvent("error", "$message. Open the file details to retry saving it.")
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
        val displayName = safeDisplayName(item.safeString("name", "chonky-download"))
        val storedType = normalizeContentType(item.optString("content_type"))
        val mimeType = if (isGenericContentType(storedType)) {
            URLConnection.guessContentTypeFromName(displayName) ?: "application/octet-stream"
        } else storedType
        val location = currentLocation()
        when (location) {
            is DownloadLocation.Custom -> publishToTree(location, source, displayName, mimeType, expectedSize, prefs, id)
            DownloadLocation.Default -> {
                if (Build.VERSION.SDK_INT < 29) publishLegacy(source, displayName, mimeType, expectedSize, prefs, id)
                else publishToMediaStore(source, displayName, mimeType, expectedSize, prefs, id)
            }
        }
    }

    /** Truthful Done: only mark done after the file is verifiably present in its final location. */
    private fun recordPublicationMetadata(
        prefs: android.content.SharedPreferences,
        id: String,
        displayName: String,
        uriString: String,
        size: Long,
        locationLabel: String,
    ) {
        val edit = prefs.edit()
            .putBoolean("done_$id", true)
            .putString("uri_$id", uriString)
            .putString("name_$id", displayName)
            .putLong("size_$id", size)
            .putLong("finished_at_$id", System.currentTimeMillis())
            .putString("location_label_$id", locationLabel)
        if (!edit.commit()) throw IOException("Could not save publication state")
        recordLastFetch("Completed", "$displayName · $locationLabel")
    }

    private fun publishToMediaStore(
        source: File,
        displayName: String,
        mimeType: String,
        expectedSize: Long,
        prefs: android.content.SharedPreferences,
        id: String,
    ) {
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

        var finalized = false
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
            if (copied != source.length() || (expectedSize >= 0 && copied != expectedSize)) {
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
            finalized = true
            recordPublicationMetadata(prefs, id, displayName, uri.toString(), copied, "Downloads")
            markVerifiedDone()
            notifyComplete(displayName, "Downloads")
        } catch (e: Exception) {
            // Only delete the row while it is still pending; never erase a finalized good file.
            if (!finalized) {
                contentResolver.delete(uri, null, null)
                prefs.edit().remove("uri_$id").commit()
            }
            throw e
        }
    }

    /** SAF publication into the user's chosen folder (internal storage, SD card, etc.). */
    private fun publishToTree(
        location: DownloadLocation.Custom,
        source: File,
        displayName: String,
        mimeType: String,
        expectedSize: Long,
        prefs: android.content.SharedPreferences,
        id: String,
    ) {
        if (!hasTreeWritePermission(location.treeUri)) {
            setEvent("need_location_repick", "Chonku can't reach ${location.displayName} anymore. Pick a folder again in Settings, then Retry.")
            throw IOException("Chonku lost access to ${location.displayName}. Pick a folder again in Settings.")
        }
        val treeRoot = try {
            DocumentsContract.getTreeDocumentId(location.treeUri)
        } catch (_: Exception) {
            setEvent("need_location_repick", "Chonku can't reach ${location.displayName} anymore. Pick a folder again in Settings, then Retry.")
            throw IOException("The chosen folder is no longer available. Pick a folder again in Settings.")
        }
        val parentUri = DocumentsContract.buildChildDocumentsUriUsingTree(location.treeUri, treeRoot)
        val savedUri = prefs.getString("uri_$id", null)?.let(Uri::parse)
        val target = if (savedUri != null) {
            try {
                val exists = contentResolver.query(savedUri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { it.count > 0 } == true
                if (exists) savedUri else null
            } catch (_: Exception) {
                setEvent("need_location_repick", "Chonku can't reach ${location.displayName} anymore. Pick a folder again in Settings, then Retry.")
                throw IOException("The chosen folder is no longer reachable. Pick a folder again in Settings.")
            }
        } else null

        var createdNew = false
        var finalized = false
        val docUri = target ?: run {
            val existing = queryChildNames(parentUri).toSet()
            val chosen = uniqueTreeName(displayName, existing)
            val doc = try {
                DocumentsContract.createDocument(contentResolver, parentUri, mimeType, chosen)
            } catch (_: Exception) {
                setEvent("need_location_repick", "Chonku can't write to ${location.displayName} anymore. Pick a folder again in Settings, then Retry.")
                throw IOException("Chonku can't write to ${location.displayName}. Pick a folder again in Settings.")
            } ?: throw IOException("Could not create the file in ${location.displayName}")
            createdNew = true
            doc
        }
        try {
            var copied = 0L
            val output = contentResolver.openOutputStream(docUri, "wt")
                ?: throw IOException("Android could not open the chosen folder")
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
            if (copied != source.length() || (expectedSize >= 0 && copied != expectedSize)) {
                throw IOException("Saved file size verification failed")
            }
            val storedSize = contentResolver.query(docUri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val column = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (column >= 0 && !cursor.isNull(column)) cursor.getLong(column) else -1L
                } else -1L
            } ?: -1L
            if (storedSize >= 0 && storedSize != copied) throw IOException("Android folder size verification failed")
            finalized = true
            recordPublicationMetadata(prefs, id, displayName, docUri.toString(), copied, location.displayName)
            markVerifiedDone()
            notifyComplete(displayName, location.displayName)
        } catch (e: Exception) {
            // Remove only an incomplete document we just created; never delete a verified file.
            if (createdNew && !finalized) {
                try { DocumentsContract.deleteDocument(contentResolver, docUri) } catch (_: Exception) { }
                prefs.edit().remove("uri_$id").commit()
            }
            throw e
        }
    }

    private fun queryChildNames(parentUri: Uri): List<String> = try {
        contentResolver.query(parentUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val names = mutableListOf<String>()
            while (cursor.moveToNext()) {
                if (index >= 0) names.add(cursor.getString(index).orEmpty())
            }
            names
        }.orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    private fun uniqueTreeName(base: String, existing: Set<String>): String {
        if (base !in existing) return base
        val dot = base.lastIndexOf('.').takeIf { it > 0 } ?: base.length
        val stem = base.substring(0, dot)
        val ext = base.substring(dot)
        var suffix = 1
        while (true) {
            val candidate = "$stem ($suffix)$ext"
            if (candidate !in existing) return candidate
            suffix++
        }
    }

    @Suppress("DEPRECATION")
    private fun publishLegacy(source: File, displayName: String, mimeType: String, expectedSize: Long, prefs: android.content.SharedPreferences, id: String) {
        if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            setEvent("need_storage_permission", id)
            throw IOException("Storage permission is needed to save files on this phone. Tap Allow, then Retry.")
        }
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not access the Downloads folder")
        val safeName = safeDisplayName(displayName)
        val savedDestination = prefs.getString("legacy_path_$id", null)?.let(::File)
        var destination = savedDestination ?: nextLegacyDestination(directory, safeName)
        if (destination.parentFile?.canonicalFile != directory.canonicalFile) throw IOException("Invalid Downloads destination")
        if (destination.isFile) {
            if (sameFileContents(source, destination)) {
                android.media.MediaScannerConnection.scanFile(this, arrayOf(destination.absolutePath), arrayOf(mimeType), null)
                recordPublicationMetadata(prefs, id, displayName, providerUriFor(destination).toString(), destination.length(), "Downloads")
                markVerifiedDone()
                notifyComplete(displayName, "Downloads")
                return
            }
            if (savedDestination != null) destination = nextLegacyDestination(directory, safeName)
        }
        val providerUri = try {
            providerUriFor(destination)
        } catch (_: Exception) {
            throw IOException("Could not prepare a safe file link for this phone")
        }
        if (savedDestination == null || destination != savedDestination) {
            val edit = prefs.edit().putString("legacy_path_$id", destination.absolutePath).putString("uri_$id", providerUri.toString())
            if (!edit.commit()) throw IOException("Could not save the Downloads location for retry")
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
            recordPublicationMetadata(prefs, id, displayName, providerUriFor(destination).toString(), destination.length(), "Downloads")
            markVerifiedDone()
            notifyComplete(displayName, "Downloads")
        } catch (e: Exception) {
            temporary.delete()
            throw e
        }
    }

    private fun providerUriFor(file: File): Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)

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
            second.inputStream().use { input ->
                val leftBuffer = ByteArray(64 * 1024)
                val rightBuffer = ByteArray(64 * 1024)
                while (true) {
                    val leftCount = left.read(leftBuffer)
                    val rightCount = input.read(rightBuffer)
                    if (leftCount != rightCount) return false
                    if (leftCount < 0) return true
                    for (index in 0 until leftCount) if (leftBuffer[index] != rightBuffer[index]) return false
                }
            }
        }
    }

    private fun createChannels() {
        val manager = getSystemService(android.app.NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(channel, "Downloads", android.app.NotificationManager.IMPORTANCE_LOW))
            manager.createNotificationChannel(NotificationChannel(completeChannel, "Download complete", android.app.NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    private fun startTypedForeground(text: String, progress: Int) {
        val note = notification(text, progress)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(foregroundId, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(foregroundId, note)
        }
    }

    private fun notification(text: String, progress: Int): android.app.Notification {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = android.app.PendingIntent.getActivity(this, 0, intent, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        val notificationsEnabled = settings().getBoolean("notifications_enabled", true)
        return android.app.Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            // Android requires an ongoing notification while a foreground service runs.
            // With notifications off, keep it minimal: no counts, no progress bar.
            .setContentText(if (notificationsEnabled) text else "Chonku is fetching")
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setProgress(if (notificationsEnabled) 100 else 0, if (notificationsEnabled) progress else 0, false)
            .build()
    }

    /** Download-complete notification after a verified Done, when the user has notifications on. */
    private fun notifyComplete(displayName: String, locationLabel: String) {
        if (!settings().getBoolean("notifications_enabled", true)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val intent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = android.app.PendingIntent.getActivity(this, displayName.hashCode(), intent, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        val note = android.app.Notification.Builder(this, completeChannel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Chonku saved a file")
            .setContentText("$displayName · $locationLabel")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        getSystemService(android.app.NotificationManager::class.java).notify(displayName.hashCode(), note)
    }

    private fun markVerifiedDone() {
        getSharedPreferences("events", MODE_PRIVATE).edit().putString("first_verified_done", "1").apply()
    }

    /** Last fetch attempt evidence, reachable at the bottom of Settings during device testing. */
    private fun recordLastFetch(outcome: String, detail: String) {
        val time = java.text.SimpleDateFormat("dd MMM, HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(System.currentTimeMillis()))
        val line = "$outcome · $detail · $time"
        getSharedPreferences("events", MODE_PRIVATE).edit().putString("last_fetch_result", line).apply()
    }

    private fun setEvent(key: String, value: String) {
        getSharedPreferences("events", MODE_PRIVATE).edit().putString(key, value).apply()
        if (key == "error") recordLastFetch("Failed", value)
        if (key == "fetch_started") recordLastFetch("Started", value)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // M14: swiping the app away must not lose pending ADDs or interrupted transfers.
        TransferScheduler.enqueue(this, wifiOnly(), delaySeconds = 5L)
    }

    private fun queueEngineShutdown() {
        if (!shutdownQueued.compareAndSet(false, true)) return
        try {
            commandExecutor.execute { NativeEngine.shutdown() }
        } catch (_: java.util.concurrent.RejectedExecutionException) { }
        commandExecutor.shutdown()
    }

    /** M15: checkpoints active transfers, marks the Android limit, and reschedules work. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        runCommand {
            val all = JSONArray(NativeEngine.list())
            for (i in 0 until all.length()) {
                val item = all.getJSONObject(i)
                val status = item.optString("status")
                if (status == "downloading" || status == "queued") {
                    val id = item.optString("id")
                    NativeEngine.pause(id)
                    PendingTransfers.markPausedByLimit(this, id, "Paused by Android (6h limit)")
                }
            }
        }
        idleStopRequested.set(true)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        TransferScheduler.enqueue(this, wifiOnly(), delaySeconds = 60L)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        if (!idleStopRequested.get()) queueEngineShutdown() else commandExecutor.shutdown()
        publicationExecutor.shutdown()
        super.onDestroy()
    }
}
