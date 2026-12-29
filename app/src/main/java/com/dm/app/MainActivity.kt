package com.dm.app

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

private val Cream = Color(0xFFFFF7EC)
private val CardWhite = Color(0xFFFFFFFF)
private val DarkCanvas = Color(0xFF1E1811)
private val DarkCard = Color(0xFF2A2118)
private val Ink = Color(0xFF2B2118)
private val Muted = Color(0xFF8A7B6B)
private val Tangerine = Color(0xFFFF7A1A)
private val TangerineInk = Color(0xFFB84D00)
private val Green = Color(0xFF5FA860)
private val Red = Color(0xFFE0524D)

data class ChunkUi(val start: Long, val end: Long, val current: Long, val checkpoints: List<Boolean>)
data class DownloadUi(
    val id: String,
    val name: String,
    val url: String,
    val total: Long,
    val downloaded: Long,
    val speed: Double,
    val status: String,
    val error: String,
    val chunks: List<ChunkUi>,
    val published: Boolean,
    val publicationError: String,
    val stalled: Boolean = false,
    val pausedByLimit: Boolean = false,
) {
    val progress get() = if (total > 0) (downloaded.toFloat() / total).coerceIn(0f, 1f) else 0f
    val etaText get() = if (!stalled && speed > 0 && total > downloaded) eta(total - downloaded, speed) else ""
    val sizeText get() = if (total > 0) "${bytes(downloaded)} / ${bytes(total)}" else "${bytes(downloaded)} downloaded · size unknown"
}

private fun parseDownloads(context: Context, stalledIds: Set<String>): List<DownloadUi> = try {
    val publication = context.getSharedPreferences("published", 0)
    val limited = PendingTransfers.pausedByLimit(context)
    val arr = JSONArray(NativeEngine.list())
    (0 until arr.length()).map { i ->
        val x = arr.getJSONObject(i)
        val id = x.optString("id")
        val ca = x.optJSONArray("chunks") ?: JSONArray()
        DownloadUi(
            id = id,
            name = x.safeString("name", "chonky-download"),
            url = x.safeString("url"),
            total = x.optLong("total"),
            downloaded = x.optLong("downloaded"),
            speed = x.optDouble("speed"),
            status = x.safeString("status", "queued"),
            error = x.safeString("error"),
            chunks = (0 until ca.length()).map { k ->
                val c = ca.getJSONObject(k)
                val cp = c.optJSONArray("checkpoints") ?: JSONArray()
                ChunkUi(c.optLong("start"), c.optLong("end"), c.optLong("current"), (0 until cp.length()).map { cp.optBoolean(it) })
            },
            published = publication.getBoolean("done_$id", false),
            publicationError = publication.getString("error_$id", "").orEmpty(),
            stalled = id in stalledIds,
            pausedByLimit = limited.containsKey(id),
        )
    }
} catch (e: Exception) {
    context.getSharedPreferences("events", 0).edit()
        .putString("error", "Chonku could not read the download list: ${e.message ?: "unknown reason"}")
        .apply()
    emptyList()
}

private fun bytes(n: Long): String {
    if (n < 0) return "—"
    val u = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = n.toDouble()
    var i = 0
    while (v >= 1024 && i < u.lastIndex) { v /= 1024; i++ }
    return "%.1f %s".format(v, u[i])
}

private fun eta(remaining: Long, speed: Double): String {
    val seconds = (remaining / speed).toLong().coerceAtLeast(0)
    return when {
        seconds < 60 -> "${seconds}s left"
        seconds < 3600 -> "${seconds / 60}m left"
        else -> "${seconds / 3600}h ${seconds % 3600 / 60}m left"
    }
}

private fun plainFetchError(raw: String): String {
    val text = raw.trim()
    return when {
        text.isEmpty() -> "This link didn't answer. Check your internet and try again."
        "429" in text -> "Server said slow down (429) — try again in a bit."
        "403" in text -> "This server said no (403). Use a direct file link you are allowed to fetch."
        "404" in text || "410" in text -> "This file wasn't found (404). Check the link."
        "timeout" in text.lowercase() || "timed out" in text.lowercase() -> "This link didn't answer in time. Try again."
        "network" in text.lowercase() || "connect" in text.lowercase() -> "No internet or the connection dropped. Check your network."
        "https" in text.lowercase() -> "Chonku only fetches secure https:// links."
        else -> text
    }
}

private fun plainStatus(status: String): String = when (status.lowercase()) {
    "downloading" -> "Fetching"
    "queued" -> "Queued"
    "paused" -> "Paused"
    "interrupted" -> "Interrupted"
    "completed" -> "Done"
    "failed" -> "Failed"
    "cancelled" -> "Cancelled"
    else -> status.replaceFirstChar { it.uppercase() }
}

class MainActivity : ComponentActivity() {
    private var openSettingsAfterNotificationPermission = false
    private var pendingStorageRetryId: String? = null
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (openSettingsAfterNotificationPermission) {
            openSettingsAfterNotificationPermission = false
            showNotificationSettings()
        }
    }
    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val id = pendingStorageRetryId
        pendingStorageRetryId = null
        if (granted && !id.isNullOrBlank()) service("PUBLISH_RETRY", id)
    }
    private var pendingFolderAction: (() -> Unit)? = null
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val action = pendingFolderAction
        pendingFolderAction = null
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        if (uri != null) {
            try {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                contentResolver.takePersistableUriPermission(uri, flags)
                val queried = try {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (index >= 0) cursor.getString(index) else null
                        } else null
                    }
                } catch (_: Exception) { null }
                val fallback = try {
                    DocumentsContract.getTreeDocumentId(uri).substringAfter(':').substringAfterLast('/')
                } catch (_: Exception) { "" }
                val label = queried?.takeIf { it.isNotBlank() } ?: fallback.ifBlank { "Chosen folder" }
                prefs.edit()
                    .putBoolean("location_asked", true)
                    .putString("location_mode", "custom")
                    .putString("location_tree_uri", uri.toString())
                    .putString("location_display_name", label)
                    .apply()
                getSharedPreferences("events", MODE_PRIVATE).edit().remove("need_location_repick").apply()
            } catch (e: Exception) {
                prefs.edit().putBoolean("location_asked", true).putString("location_mode", "default").apply()
                getSharedPreferences("events", MODE_PRIVATE).edit()
                    .putString("error", "Could not use that folder (${e.message ?: "unknown reason"}). Saved to Downloads instead.")
                    .apply()
            }
        } else {
            prefs.edit().putBoolean("location_asked", true).apply()
        }
        action?.invoke()
    }
    internal var sharedUrl by mutableStateOf("")
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sharedUrl = extractSharedUrl(intent)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                NativeEngine.init(filesDir.absolutePath)
                val wifiOnly = getSharedPreferences("prefs", 0).getBoolean("wifi_only", true)
                val metered = try { getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered } catch (_: Exception) { true }
                if (wifiOnly && metered) {
                    getSharedPreferences("events", 0).edit().putString("metered_waiting", "Waiting for Wi-Fi before resuming on mobile data.").apply()
                    return@launch
                }
                val list = JSONArray(NativeEngine.list())
                for (i in 0 until list.length()) {
                    val d = list.getJSONObject(i)
                    if (d.optString("status") == "interrupted" && getSharedPreferences("prefs", 0).getBoolean("resumable", true)) {
                        val intent = Intent(this@MainActivity, DownloadService::class.java)
                            .setAction("RESUME").putExtra("id", d.optString("id"))
                        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
                    }
                }
            } catch (e: Exception) {
                getSharedPreferences("events", 0).edit()
                    .putString("error", "Chonku could not prepare the transfer engine: ${e.message ?: "unknown reason"}")
                    .apply()
            }
        }
        setContent {
            val appPrefs = remember { getSharedPreferences("prefs", 0) }
            var themeChoice by remember { mutableStateOf(appPrefs.getString("theme", "System") ?: "System") }
            val dark = when (themeChoice) { "Light" -> false; "Dark" -> true; else -> isSystemInDarkTheme() }
            val canvas = if (dark) DarkCanvas else Cream
            val card = if (dark) DarkCard else CardWhite
            val text = if (dark) Cream else Ink
            MaterialTheme(
                colorScheme = if (dark) darkColorScheme(primary = Tangerine, background = canvas, surface = card, onSurface = text, secondary = Green, error = Red)
                else lightColorScheme(primary = Tangerine, background = canvas, surface = card, onSurface = text, secondary = Green, error = Red),
            ) { AppUi(this, canvas, card, text, themeChoice) { choice -> themeChoice = choice; appPrefs.edit().putString("theme", choice).apply() } }
        }
    }

    internal fun requestOnboardingPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    internal fun chooseFolder(then: (() -> Unit)? = null) {
        pendingFolderAction = then
        try { folderPicker.launch(null) }
        catch (_: Exception) {
            pendingFolderAction = null
            getSharedPreferences("prefs", MODE_PRIVATE).edit()
                .putBoolean("location_asked", true)
                .putString("location_mode", "default").apply()
            then?.invoke()
        }
    }

    internal fun useDefaultLocation(then: (() -> Unit)? = null) {
        getSharedPreferences("prefs", MODE_PRIVATE).edit()
            .putBoolean("location_asked", true)
            .putString("location_mode", "default")
            .remove("location_tree_uri")
            .remove("location_display_name")
            .apply()
        then?.invoke()
    }

    internal fun locationSummary(): String {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        return if (prefs.getString("location_mode", "default") == "custom") {
            prefs.getString("location_display_name", null)?.takeIf { it.isNotBlank() } ?: "Chosen folder"
        } else "Default (Downloads)"
    }

    internal fun publishedPrefsSnapshot(): Map<String, String?> =
        getSharedPreferences("published", MODE_PRIVATE).all.mapValues { it.value?.toString() }

    internal fun restorePublishedPrefs(snapshot: Map<String, String?>) {
        val edit = getSharedPreferences("published", MODE_PRIVATE).edit().clear()
        for ((key, value) in snapshot) {
            when (value) {
                null -> edit.remove(key)
                "true" -> edit.putBoolean(key, true)
                "false" -> edit.putBoolean(key, false)
                else -> {
                    val long = value.toLongOrNull()
                    if (long != null && (key.startsWith("size_") || key.startsWith("finished_at_") || key.startsWith("started_at_") || key.startsWith("retry_"))) {
                        edit.putLong(key, long)
                    } else if (long != null && value.matches(Regex("-?\\d+")) && key.startsWith("attempts_")) {
                        edit.putInt(key, long.toInt())
                    } else edit.putString(key, value)
                }
            }
        }
        edit.apply()
        service("SYNC")
    }

    internal fun requestStoragePermission(id: String) {
        if (Build.VERSION.SDK_INT in 23..28) {
            pendingStorageRetryId = id
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    internal fun openNotificationSettings() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            openSettingsAfterNotificationPermission = true
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else showNotificationSettings()
    }

    private fun showNotificationSettings() {
        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    internal fun service(action: String, id: String = "", u: String = "", n: String = "") {
        val i = Intent(this, DownloadService::class.java).setAction(action).putExtra("id", id).putExtra("url", u).putExtra("name", n)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    internal fun clearLocalHistory(deleteFiles: Boolean) {
        val i = Intent(this, DownloadService::class.java)
            .setAction("CLEAR_ALL").putExtra("delete_files", deleteFiles)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        sharedUrl = extractSharedUrl(intent)
    }

    internal fun clearSharedUrl() { sharedUrl = "" }

    private fun extractSharedUrl(intent: Intent?): String {
        if (intent == null) return ""
        val sharedText = when (intent.action) {
            Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
            Intent.ACTION_VIEW -> intent.dataString.orEmpty()
            else -> ""
        }.trim()
        if (sharedText.isBlank()) return ""
        val candidate = Regex("https?://[^\\s<>\\\"']+", RegexOption.IGNORE_CASE)
            .find(sharedText)?.value
            ?.trimEnd('.', ',', ';', ':', ')', ']', '}')
            ?: return ""
        return if (SourceAdapterRegistry.resolve(candidate) is SourceDecision.InvalidUrl) "" else candidate
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppUi(
    activity: MainActivity,
    canvas: Color,
    card: Color,
    textColor: Color,
    themeChoice: String,
    onThemeChoiceChange: (String) -> Unit,
) {
    val ctx = activity
    val prefs = remember { ctx.getSharedPreferences("prefs", 0) }
    val events = remember { ctx.getSharedPreferences("events", 0) }
    val onboardingPrefs = remember { ctx.getSharedPreferences("onboarding", 0) }
    var onboardingComplete by remember { mutableStateOf(onboardingPrefs.getBoolean("complete", false)) }
    var screen by remember { mutableStateOf(if (onboardingComplete) "Downloads" else "Onboarding") }
    var selectedId by remember { mutableStateOf("") }
    var pasteLink by remember { mutableStateOf("") }
    var showAddSheet by remember { mutableStateOf(activity.sharedUrl.isNotBlank() && onboardingComplete) }
    var items by remember { mutableStateOf(parseDownloads(ctx, emptySet())) }
    var eventError by remember { mutableStateOf("") }
    var url by remember { mutableStateOf(activity.sharedUrl) }
    var filename by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf("") }
    var nameNote by remember { mutableStateOf("") }
    var probedMime by remember { mutableStateOf("") }
    var probedServerName by remember { mutableStateOf("") }
    var probeBusy by remember { mutableStateOf(false) }
    var probeOk by remember { mutableStateOf(false) }
    var probeTypeLabel by remember { mutableStateOf("") }
    var probeSize by remember { mutableLongStateOf(0L) }
    var probeRanges by remember { mutableStateOf(false) }
    var unsupportedMessage by remember { mutableStateOf("") }
    var invalidMessage by remember { mutableStateOf("") }
    var headshakeTrigger by remember { mutableIntStateOf(0) }
    var pageScan by remember { mutableStateOf<PageScanResult?>(null) }
    var pageScanBusy by remember { mutableStateOf(false) }
    var showNotificationBanner by remember { mutableStateOf(false) }
    var meteredNotice by remember { mutableStateOf("") }
    var notificationsEnabled by remember { mutableStateOf(ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) }
    val animationsEnabled = try { Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f } catch (_: Exception) { true }
    val reducedMotion = !animationsEnabled
    var resumable by remember { mutableStateOf(prefs.getBoolean("resumable", true)) }
    var wifiOnly by remember { mutableStateOf(prefs.getBoolean("wifi_only", true)) }
    var workers by remember { mutableIntStateOf(prefs.getInt("workers", 4)) }
    var locationMode by remember { mutableStateOf(prefs.getString("location_mode", "default") ?: "default") }
    var locationLabel by remember { mutableStateOf(ctx.locationSummary()) }
    var showLocationPopup by remember { mutableStateOf(false) }
    var pendingStartAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showRepickPrompt by remember { mutableStateOf(false) }
    var selectedPageUrls by remember { mutableStateOf<Set<String>>(emptySet()) }
    var notificationsOn by remember { mutableStateOf(prefs.getBoolean("notifications_enabled", true)) }
    var showClearDialog by remember { mutableStateOf(false) }
    var deleteFilesWithHistory by remember { mutableStateOf(false) }
    var undoSnapshot by remember { mutableStateOf<Map<String, String?>?>(null) }
    var pendingStart by remember { mutableStateOf<DownloadUi?>(null) }
    var pendingStartAt by remember { mutableLongStateOf(0L) }
    var lastFetchResult by remember { mutableStateOf(events.getString("last_fetch_result", "").orEmpty()) }
    var cardView by remember { mutableStateOf(prefs.getBoolean("card_view", true)) }
    val viewToggleInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val listToggleInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val fetchBarInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val downloadListState = rememberLazyListState()
    val lastDownloaded = remember { mutableMapOf<String, Long>() }
    val lastChangeAt = remember { mutableMapOf<String, Long>() }

    LaunchedEffect(Unit) {
        while (true) {
            val now = System.currentTimeMillis()
            val snapshot = parseDownloads(ctx, emptySet())
            val stalled = mutableSetOf<String>()
            for (d in snapshot) {
                val prev = lastDownloaded[d.id]
                if (d.status == "downloading") {
                    if (prev == null || d.downloaded != prev) {
                        lastDownloaded[d.id] = d.downloaded
                        lastChangeAt[d.id] = now
                    } else if (now - (lastChangeAt[d.id] ?: now) > 2000L) {
                        stalled += d.id
                    }
                } else {
                    lastDownloaded.remove(d.id)
                    lastChangeAt.remove(d.id)
                }
            }
            items = parseDownloads(ctx, stalled)

            val storageId = events.getString("need_storage_permission", null)
            if (!storageId.isNullOrBlank()) {
                events.edit().remove("need_storage_permission").apply()
                ctx.requestStoragePermission(storageId)
            }
            val doneEvent = events.getString("first_verified_done", null)
            if (doneEvent != null) {
                events.edit().remove("first_verified_done").apply()
                if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    showNotificationBanner = true
                }
            }
            val repick = events.getString("need_location_repick", null)
            if (repick != null) {
                events.edit().remove("need_location_repick").apply()
                locationMode = prefs.getString("location_mode", "default") ?: "default"
                locationLabel = ctx.locationSummary()
                showRepickPrompt = true
            }
            meteredNotice = events.getString("metered_waiting", "").orEmpty()
            eventError = events.getString("error", "").orEmpty()
            lastFetchResult = events.getString("last_fetch_result", "").orEmpty()
            if (pendingStart != null) {
                if (items.isNotEmpty() || eventError.isNotBlank()) {
                    pendingStart = null
                } else if (now - pendingStartAt > 15_000L) {
                    pendingStart = null
                    val msg = "Starting your download took too long. Check your connection and tap Retry."
                    events.edit().putString("error", msg).apply()
                    eventError = msg
                }
            }
            delay(1000)
        }
    }

    LaunchedEffect(activity.sharedUrl, onboardingComplete) {
        if (activity.sharedUrl.isNotBlank() && onboardingComplete) {
            url = activity.sharedUrl
            filename = ""
            hint = ""
            probeBusy = false; probeOk = false; probedMime = ""; probeTypeLabel = ""
            unsupportedMessage = ""; invalidMessage = ""; pageScan = null
            showAddSheet = true; screen = "Downloads"
            activity.clearSharedUrl()
        }
    }

    LaunchedEffect(screen) {
        if (screen == "Settings") while (true) {
            notificationsEnabled = ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
            delay(1000)
        }
    }

    LaunchedEffect(undoSnapshot) {
        if (undoSnapshot != null) {
            delay(10_000)
            undoSnapshot = null
        }
    }

    val selected = items.firstOrNull { it.id == selectedId }

    /** First-time location choice sits right at the moment a download is started. */
    fun beginDownload(action: () -> Unit) {
        if (prefs.getBoolean("location_asked", false)) { action(); return }
        pendingStartAction = action
        showLocationPopup = true
    }

    fun applyDefaultLocation(action: (() -> Unit)? = null) {
        ctx.useDefaultLocation(action)
        locationMode = "default"
        locationLabel = ctx.locationSummary()
        showLocationPopup = false
    }

    /** Show a card immediately and surface any start failure instead of failing silently. */
    fun startFetch(targetUrl: String, targetName: String, knownSize: Long = 0L) {
        val cleanName = safeJsonText(targetName.trim(), "chonky-download")
        pendingStart = DownloadUi(
            id = "pending_${System.currentTimeMillis()}",
            name = cleanName,
            url = targetUrl,
            total = knownSize,
            downloaded = 0L,
            speed = 0.0,
            status = "queued",
            error = "",
            chunks = emptyList(),
            published = false,
            publicationError = "",
        )
        pendingStartAt = System.currentTimeMillis()
        eventError = ""
        hint = ""
        events.edit().remove("error").remove("fetch_started").apply()
        try {
            ctx.service("ADD", u = targetUrl, n = cleanName)
        } catch (e: Exception) {
            pendingStart = null
            val message = "Could not start this download: ${e.message ?: "unknown reason"}"
            events.edit().putString("error", message).apply()
            hint = message
        }
    }

    suspend fun probeLink() {
        val requested = url.trim()
        if (requested.isBlank()) { probeOk = false; invalidMessage = "Paste a direct file link"; return }
        pageScan = null
        probeBusy = true; probeOk = false; hint = ""; unsupportedMessage = ""; invalidMessage = ""
        when (val source = SourceAdapterRegistry.resolve(requested)) {
            is SourceDecision.DirectHttp -> {
                val result = withContext(Dispatchers.IO) {
                    try { org.json.JSONObject(NativeEngine.probe(source.url)) }
                    catch (e: Exception) { org.json.JSONObject().put("ok", false).put("error", e.message ?: "Link check failed") }
                }
                if (url.trim() != requested) { probeBusy = false; return }
                if (result.optBoolean("ok")) {
                    val mime = result.safeString("content_type", "application/octet-stream")
                    val serverName = result.safeString("filename")
                    val finalUrl = result.safeString("final_url", source.url)
                    val fallback = Uri.parse(finalUrl).lastPathSegment?.takeIf { it.isNotBlank() } ?: "chonky-download"
                    val decision = chooseDownloadName(filename, serverName, fallback, mime)
                    probedMime = mime; probedServerName = serverName; filename = decision.name
                    nameNote = decision.warning.orEmpty(); probeTypeLabel = decision.typeLabel
                    probeSize = result.optLong("size"); probeRanges = result.optBoolean("ranges"); probeOk = true
                } else {
                    hint = result.safeString("error", "Link check failed")
                }
            }
            is SourceDecision.UnsupportedPage -> {
                unsupportedMessage = source.message
                headshakeTrigger += 1
            }
            is SourceDecision.InvalidUrl -> {
                invalidMessage = source.message
                headshakeTrigger += 1
            }
        }
        probeBusy = false
    }

    suspend fun scanPage() {
        val requested = url.trim()
        if (requested.isBlank()) { invalidMessage = "Paste a public https:// page link"; return }
        probeBusy = true; pageScanBusy = true; pageScan = null; probeOk = false
        unsupportedMessage = ""; invalidMessage = ""; hint = ""
        val result = withContext(Dispatchers.IO) { LinkFinder.scan(requested) }
        selectedPageUrls = emptySet()
        if (result.refusal != null) {
            unsupportedMessage = result.refusal
            headshakeTrigger += 1
        } else {
            pageScan = result
            // Lazy size/type enrichment for a bounded subset, after results are already on screen.
            activity.lifecycleScope.launch(Dispatchers.IO) {
                val enriched = LinkFinder.probeVisible(result.files)
                if (pageScan?.pageUrl == result.pageUrl) pageScan = result.copy(files = enriched)
            }
        }
        pageScanBusy = false; probeBusy = false
    }

    fun openAdd(withText: String = url) {
        url = withText; filename = ""; hint = ""; nameNote = ""; probedMime = ""
        probedServerName = ""; probeTypeLabel = ""; probeOk = false; probeSize = 0L
        probeRanges = false; probeBusy = false; unsupportedMessage = ""; invalidMessage = ""
        pageScan = null; selectedPageUrls = emptySet(); showAddSheet = true; screen = "Downloads"
    }

    fun finishOnboarding() {
        onboardingPrefs.edit().putBoolean("complete", true).apply()
        onboardingComplete = true
        screen = "Downloads"
    }

    Scaffold(
        containerColor = canvas,
        floatingActionButton = {
            if (screen == "Downloads") {
                FloatingActionButton(onClick = { openAdd() }, containerColor = Tangerine, contentColor = Color.White) {
                    Icon(Icons.Default.Add, "Fetch a file")
                }
            }
        },
        bottomBar = {
            if (screen != "Details" && screen != "Onboarding") NavigationBar(containerColor = card) {
                listOf("Downloads", "Settings").forEach { label ->
                    NavigationBarItem(
                        selected = screen == label,
                        onClick = { screen = label },
                        icon = { Icon(if (label == "Downloads") Icons.Default.Download else Icons.Default.Settings, null) },
                        label = { Text(label) },
                    )
                }
            }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(horizontal = 18.dp)) {
            when (screen) {
                "Onboarding" -> OnboardingScreen(animationsEnabled = animationsEnabled, onContinue = { finishOnboarding() })
                "Downloads" -> {
                    Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Image(painterResource(if (canvas == DarkCanvas) R.drawable.logo_lockup_dark else R.drawable.logo_lockup), "ChonkyFetch", modifier = Modifier.height(44.dp).weight(1f), contentScale = ContentScale.Fit, alignment = Alignment.CenterStart)
                        IconButton(onClick = { screen = "Settings" }) { Icon(Icons.Default.Settings, "Settings", tint = Muted) }
                    }
                    Box(Modifier.fillMaxWidth().height(52.dp).clipToBounds()) {
                        FallingChunks(reducedMotion = reducedMotion, count = 10)
                        Row(Modifier.fillMaxWidth().background(card, RoundedCornerShape(18.dp)).padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Image(painterResource(R.drawable.link_icon), "", modifier = Modifier.size(28.dp), contentScale = ContentScale.Fit)
                            Spacer(Modifier.width(10.dp))
                            Box(Modifier.weight(1f)) {
                                if (pasteLink.isBlank()) Text("Paste a direct file link", color = Muted, fontSize = 14.sp)
                                BasicTextField(value = pasteLink, onValueChange = { pasteLink = it }, singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface), modifier = Modifier.fillMaxWidth())
                            }
                            Spacer(Modifier.width(8.dp))
                            Button(onClick = { openAdd(pasteLink) }, modifier = Modifier.then(squashOnPress(fetchBarInteraction, reducedMotion)), shape = RoundedCornerShape(14.dp), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp), colors = ButtonDefaults.buttonColors(contentColor = Color.White), interactionSource = fetchBarInteraction) { Text("Fetch", color = Color.White) }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.fillMaxWidth().then(squashOnPress(viewToggleInteraction, reducedMotion)),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val views = listOf(false to "List", true to "Cards")
                        views.forEach { (isCard, label) ->
                            val selected = cardView == isCard
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    cardView = isCard
                                    prefs.edit().putBoolean("card_view", isCard).apply()
                                },
                                label = { Text(label, color = if (selected) Color.White else textColor, fontSize = 12.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = Tangerine,
                                    selectedLabelColor = Color.White,
                                ),
                                interactionSource = if (isCard) viewToggleInteraction else listToggleInteraction,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    if (showNotificationBanner) {
                        SettingCard {
                            Text("Your file is safely in Downloads", fontWeight = FontWeight.SemiBold)
                            Text("Want a note when Chonku finishes the next one?", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 3.dp))
                            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { showNotificationBanner = false; ctx.requestOnboardingPermission() }, colors = ButtonDefaults.buttonColors(contentColor = Color.White)) { Text("Allow notifications", color = Color.White) }
                                TextButton(onClick = { showNotificationBanner = false }) { Text("Not now", color = Muted) }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    if (meteredNotice.isNotBlank()) {
                        SettingCard {
                            Text(meteredNotice, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = {
                                    wifiOnly = false
                                    prefs.edit().putBoolean("wifi_only", false).apply()
                                    meteredNotice = ""
                                    ctx.service("RESUME_PENDING")
                                }) { Text("Use mobile data this time", color = TangerineInk) }
                                TextButton(onClick = { meteredNotice = "" }) { Text("Wait for Wi-Fi", color = Muted) }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    if (eventError.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        SettingCard {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Image(painterResource(R.drawable.chonku_headshake), "Chonku says something went wrong", modifier = Modifier.size(44.dp), contentScale = ContentScale.Fit)
                                Spacer(Modifier.width(8.dp))
                                Text(plainFetchError(eventError), color = Red, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                IconButton(onClick = { events.edit().remove("error").apply(); eventError = "" }) { Icon(Icons.Default.Close, "Dismiss", tint = Red) }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = { events.edit().remove("error").apply(); eventError = ""; ctx.service("SYNC") }) { Text("Retry", color = TangerineInk) }
                            }
                        }
                    }
                    val waitingCard = pendingStart
                    val active = (if (waitingCard != null) listOf(waitingCard) else emptyList()) +
                        items.filter { it.status in setOf("downloading", "queued", "paused", "interrupted", "failed") || (it.status == "completed" && !it.published) }
                    val completed = items.filter { it.status == "completed" && it.published }
                    val parallaxDp = (downloadListState.firstVisibleItemScrollOffset % 120) / 20f
                    if (active.isEmpty() && completed.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            ChonkuStateArt("empty", isProbing = false, pausedByLimit = false, verifiedDone = false, reducedMotion = reducedMotion, size = 180.dp)
                            Spacer(Modifier.height(14.dp))
                            Text("No downloads yet", color = MaterialTheme.colorScheme.onSurface, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(6.dp))
                            Text("Tap + and paste a direct file link. Chonku will fetch it for you.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            Spacer(Modifier.height(16.dp))
                            Button(onClick = { openAdd("") }, shape = RoundedCornerShape(16.dp), colors = ButtonDefaults.buttonColors(contentColor = Color.White)) { Text("Fetch your first file", color = Color.White) }
                        }
                    } else LazyColumn(state = downloadListState, modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(top = 14.dp, bottom = 18.dp)) {
                        if (active.isNotEmpty()) { item { SectionHeading("Active", textColor) }; items(active, key = { it.id }) { d -> StaggerEntry(index = active.indexOf(d), reducedMotion = reducedMotion) { if (cardView) DownloadCard(d, textColor, reducedMotion, parallaxDp, onOpen = { selectedId = d.id; screen = "Details" }, onAction = { a, id -> if (waitingCard != null && d.id == waitingCard.id) { events.edit().putString("error", "Starting your download. Try again in a moment.").apply() } else ctx.service(a, id) }) else DownloadListRow(d, textColor, reducedMotion, parallaxDp, onOpen = { selectedId = d.id; screen = "Details" }) } } }
                        if (completed.isNotEmpty()) { item { SectionHeading("Completed", textColor) }; items(completed, key = { it.id }) { d -> StaggerEntry(index = completed.indexOf(d), reducedMotion = reducedMotion) { if (cardView) DownloadCard(d, textColor, reducedMotion, parallaxDp, onOpen = { selectedId = d.id; screen = "Details" }, onAction = { a, id -> ctx.service(a, id) }) else DownloadListRow(d, textColor, reducedMotion, parallaxDp, onOpen = { selectedId = d.id; screen = "Details" }) } } }
                    }
                }
                "Settings" -> {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                        Header("PREFERENCES", "Settings", textColor, onBack = { screen = "Downloads" })

                        // 1. Download location
                        SettingCard {
                            Text("Download location", fontWeight = FontWeight.SemiBold)
                            Text("Saved to: $locationLabel", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 3.dp))
                            Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        ctx.chooseFolder {
                                            locationMode = prefs.getString("location_mode", "default") ?: "default"
                                            locationLabel = ctx.locationSummary()
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                ) { Text("Change folder") }
                                TextButton(onClick = { applyDefaultLocation() }) { Text("Reset to default", color = TangerineInk) }
                            }
                        }
                        Spacer(Modifier.height(12.dp))

                        // 2. Notifications toggle
                        SettingCard {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Notifications", fontWeight = FontWeight.SemiBold)
                                    Text(
                                        if (notificationsOn) "Chonku tells you when a file is saved." else "Off: no complete or progress alerts. Android still shows a minimal background notice while fetching.",
                                        color = Muted, fontSize = 13.sp,
                                    )
                                }
                                Switch(notificationsOn, {
                                    notificationsOn = it
                                    prefs.edit().putBoolean("notifications_enabled", it).apply()
                                    showNotificationBanner = false
                                    if (it) ctx.requestOnboardingPermission()
                                }, colors = brandSwitchColors())
                            }
                        }
                        Spacer(Modifier.height(12.dp))

                        // 3. Download history
                        SettingCard {
                            Row(Modifier.fillMaxWidth().clickable { screen = "History" }.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Download history", fontWeight = FontWeight.SemiBold)
                                    Text("${items.size} transfer(s) on this phone, newest first.", color = Muted, fontSize = 13.sp)
                                }
                                Icon(Icons.Default.History, "Open download history", tint = Muted)
                            }
                        }
                        Spacer(Modifier.height(12.dp))

                        // 4. Clear download history / local data
                        OutlinedButton(onClick = { showClearDialog = true }, modifier = Modifier.fillMaxWidth()) { Text("Clear download history / local data") }
                        val snapshot = undoSnapshot
                        if (snapshot != null) {
                            Spacer(Modifier.height(8.dp))
                            Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("History cleared", color = textColor, fontSize = 13.sp, modifier = Modifier.weight(1f))
                                TextButton(onClick = { ctx.restorePublishedPrefs(snapshot); undoSnapshot = null }) { Text("Undo", color = TangerineInk) }
                            }
                        }
                        Spacer(Modifier.height(12.dp))

                        SettingCard {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Resumable downloads", fontWeight = FontWeight.SemiBold)
                                    Text("Keep finished pieces so Chonku can pick up where it left off.", color = Muted, fontSize = 13.sp)
                                }
                                Switch(resumable, { resumable = it; prefs.edit().putBoolean("resumable", it).apply() }, colors = brandSwitchColors())
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        SettingCard {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Wi-Fi only", fontWeight = FontWeight.SemiBold)
                                    Text("Don't use mobile data to automatically pick up a paused download.", color = Muted, fontSize = 13.sp)
                                }
                                Switch(wifiOnly, { wifiOnly = it; prefs.edit().putBoolean("wifi_only", it).apply() }, colors = brandSwitchColors())
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        SettingCard {
                            Text("Connections", fontWeight = FontWeight.SemiBold)
                            Text("More connections can be faster. Some servers limit them.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 3.dp))
                            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { workers = (workers - 1).coerceAtLeast(1); prefs.edit().putInt("workers", workers).apply() }) { Icon(Icons.Default.Remove, "Fewer connections", tint = TangerineInk) }
                                Text("$workers", color = MaterialTheme.colorScheme.onSurface, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                                IconButton(onClick = { workers = (workers + 1).coerceAtMost(8); prefs.edit().putInt("workers", workers).apply() }) { Icon(Icons.Default.Add, "More connections", tint = TangerineInk) }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        SettingCard {
                            Text("Theme", fontWeight = FontWeight.SemiBold)
                            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("System", "Light", "Dark").forEach { choice ->
                                    FilterChip(selected = themeChoice == choice, onClick = { onThemeChoiceChange(choice) }, label = { Text(choice) })
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(onClick = { ctx.service("CLEAR"); items = parseDownloads(ctx, emptySet()) }, modifier = Modifier.fillMaxWidth()) { Text("Clear completed and failed") }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = { ctx.service("RESET"); resumable = true; wifiOnly = true; workers = 4; notificationsOn = true; onThemeChoiceChange("System") }, modifier = Modifier.fillMaxWidth()) { Text("Reset preferences") }
                        Spacer(Modifier.height(12.dp))
                        SettingCard {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Image(painterResource(R.drawable.chonku_header), "ChonkyFetch", modifier = Modifier.size(64.dp), contentScale = ContentScale.Fit)
                                Spacer(Modifier.width(12.dp))
                                Column {
                                    Text("ChonkyFetch", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                    Text("Big files. Chonky downloads.", color = Muted, fontSize = 13.sp)
                                    Text("Version ${ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName}", color = Muted, fontSize = 12.sp)
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))

                        // 5. Privacy note
                        SettingCard {
                            Text("Your phone, your stuff", fontWeight = FontWeight.SemiBold)
                            Text(
                                "History, links, and settings stay on this phone only. Chonku talks to no server, sends no analytics, and keeps no account. The only network calls are downloads and link scans you start yourself. Clear everything right here, or delete the app's data from Android Settings anytime.",
                                color = Muted, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                        Spacer(Modifier.height(14.dp))

                        // 6. Credits footer — very bottom
                        val creditLine = buildAnnotatedString {
                            append("Made by ")
                            append("Aashirwad Sharma")
                            append(" Muse (Dr. Doom), Codex, Antigravity, OpenCode, OpenRouter, Claude and GitHub Copilot")
                        }
                        Text(creditLine, color = Muted, fontSize = 10.sp, lineHeight = 14.sp)
                        Spacer(Modifier.height(2.dp))
                        Text("We are making an app, not brown rang.", color = Muted, fontSize = 10.sp)
                        Spacer(Modifier.height(12.dp))
                        if (lastFetchResult.isNotBlank()) {
                            SettingCard {
                                Text("Last fetch", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                Text(lastFetchResult, color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 3.dp))
                            }
                            Spacer(Modifier.height(12.dp))
                        }
                    }
                }
                "History" -> DownloadHistoryScreen(items, ctx, textColor, onBack = { screen = "Downloads" })
                "Details" -> {
                    if (selected == null) Text("Transfer is no longer available", color = Muted) else {
                        val publicationPrefs = ctx.getSharedPreferences("published", 0)
                        val publishedUri = publicationPrefs.getString("uri_${selected.id}", null)?.let(Uri::parse)
                        DetailsScreen(
                            selected,
                            textColor = textColor,
                            reducedMotion = reducedMotion,
                            onBack = { screen = "Downloads" },
                            onPauseResume = { ctx.service(if (selected.status == "downloading") "PAUSE" else "RESUME", selected.id) },
                            onCancel = { ctx.service("CANCEL", selected.id) },
                            onRetryPublication = { ctx.service("PUBLISH_RETRY", selected.id) },
                            publishedUri = publishedUri,
                            onOpen = { uri -> val type = ctx.contentResolver.getType(uri) ?: "*/*"; ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) },
                            onShare = { uri -> val type = ctx.contentResolver.getType(uri) ?: "*/*"; ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share file")) },
                        )
                    }
                }
            }
        }
    }

    if (showAddSheet) ModalBottomSheet(
        onDismissRequest = { showAddSheet = false; probeBusy = false; screen = "Downloads" },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.paw_mark), "", modifier = Modifier.size(28.dp))
                Spacer(Modifier.width(10.dp))
                Text("Fetch a file", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
            }
            Text("Paste a direct https:// file link, such as https://example.com/video.mp4. Chonku checks it before fetching.", color = Muted, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = url,
                onValueChange = { url = it; hint = ""; nameNote = ""; probedMime = ""; probedServerName = ""; probeTypeLabel = ""; probeOk = false; probeBusy = false; pageScan = null; unsupportedMessage = ""; invalidMessage = "" },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Paste a direct file link or a public page") },
                singleLine = true,
                trailingIcon = {
                    Row {
                        IconButton(onClick = { val clip = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager; url = clip.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty(); hint = ""; probeOk = false; probeBusy = false; pageScan = null }) { Icon(Icons.Default.ContentPaste, "Paste link") }
                        IconButton(onClick = { url = ""; hint = ""; probeOk = false; probeBusy = false; pageScan = null; filename = ""; unsupportedMessage = ""; invalidMessage = "" }) { Icon(Icons.Default.Close, "Clear link") }
                    }
                },
            )
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { activity.lifecycleScope.launch { probeLink() } }) { Text("Check link", color = TangerineInk) }
                TextButton(onClick = { activity.lifecycleScope.launch { scanPage() } }) { Text("Find files on a page", color = TangerineInk) }
            }
            if (probeBusy) Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Image(painterResource(R.drawable.chonku_sniffing), "Chonku sniffing a link", modifier = Modifier.size(120.dp), contentScale = ContentScale.Fit)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Tangerine, strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(if (pageScanBusy) "Chonku is looking through the page..." else "Chonku is sniffing the link...", color = Muted, fontSize = 13.sp)
                }
            }
            if (unsupportedMessage.isNotBlank()) {
                ChonkuHeadshake(trigger = headshakeTrigger, reducedMotion = reducedMotion)
                Text("That's a page, not a direct file", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.align(Alignment.CenterHorizontally))
                Text(unsupportedMessage, color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
            }
            if (invalidMessage.isNotBlank() || hint.isNotBlank()) {
                val sheetError = plainFetchError(invalidMessage.ifBlank { hint })
                Spacer(Modifier.height(8.dp))
                SettingCard {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Image(painterResource(R.drawable.chonku_headshake), "Chonku says this link didn't work", modifier = Modifier.size(48.dp), contentScale = ContentScale.Fit)
                        Spacer(Modifier.width(10.dp))
                        Text(sheetError, color = Red, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { activity.lifecycleScope.launch { probeLink() } }) { Text("Retry", color = TangerineInk) }
                    }
                }
            }

            val scan = pageScan
            if (scan != null) {
                Spacer(Modifier.height(10.dp))
                SectionHeading("Is page ki files", textColor)
                if (scan.files.isEmpty()) Text("No direct files found on this page.", color = Muted, fontSize = 13.sp)
                else {
                    Text("Tap the files you want, then hit Download.", color = Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    scan.files.forEach { link ->
                        val checked = link.url in selectedPageUrls
                        PageCandidateRow(link, textColor, selected = checked, onTap = {
                            selectedPageUrls = if (checked) selectedPageUrls - link.url else selectedPageUrls + link.url
                        })
                    }
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            val chosen = scan.files.filter { it.url in selectedPageUrls }
                            if (chosen.isNotEmpty()) {
                                beginDownload {
                                    chosen.forEach { startFetch(it.url, it.name, it.size) }
                                }
                                showAddSheet = false; pageScan = null; url = ""; pasteLink = ""
                                selectedPageUrls = emptySet()
                            }
                        },
                        enabled = selectedPageUrls.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(contentColor = Color.White),
                    ) {
                        Text("Download (${selectedPageUrls.size})", color = Color.White, fontWeight = FontWeight.SemiBold)
                    }
                }
                if (scan.streamLinksSkipped > 0) {
                    Text("${scan.streamLinksSkipped} stream playlist link(s) were skipped. Chonku doesn't stitch HLS or DASH yet.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                }
                Spacer(Modifier.height(12.dp))
                SectionHeading("Page pe aur mila", textColor)
                if (scan.other.isEmpty()) Text("Nothing else found on this page.", color = Muted, fontSize = 13.sp)
                else scan.other.forEach { link ->
                    PageCandidateRow(link, textColor, onTap = {
                        openAdd(link.url)
                        activity.lifecycleScope.launch { probeLink() }
                    })
                }
            }

            if (probeOk) {
                SettingCard { Text("${probeTypeLabel}  ·  ${bytes(probeSize)}  ·  ${if (probeRanges) "Resumes when the server allows it" else "One stream, no pause"}", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Medium) }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(value = filename, onValueChange = { value -> if (!hasLockedExtension(probedMime)) { filename = value } else { val decision = chooseDownloadName(value, probedServerName, "chonky-download", probedMime); filename = decision.name; nameNote = decision.warning.orEmpty() } }, modifier = Modifier.fillMaxWidth(), label = { Text(if (hasLockedExtension(probedMime)) "File name (extension locked to detected type)" else "File name (edit if you like)") }, singleLine = true)
                if (nameNote.isNotBlank()) Text(nameNote, color = TangerineInk, fontSize = 12.sp, modifier = Modifier.padding(top = 5.dp))
                Text("Connections: ${prefs.getInt("workers", 4)}", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp, bottom = 12.dp))
            }
            Button(
                onClick = {
                    if (probeOk) {
                        val source = SourceAdapterRegistry.resolve(url)
                        if (source is SourceDecision.DirectHttp) {
                            val targetUrl = source.url
                            val targetName = filename
                            beginDownload {
                                startFetch(targetUrl, targetName, probeSize)
                            }
                            showAddSheet = false; screen = "Downloads"; url = ""; filename = ""; pasteLink = ""; hint = ""
                            nameNote = ""; probedMime = ""; probedServerName = ""; probeTypeLabel = ""; probeOk = false; probeSize = 0L; probeRanges = false
                            unsupportedMessage = ""; invalidMessage = ""; pageScan = null; selectedPageUrls = emptySet()
                        }
                    }
                },
                enabled = probeOk && !probeBusy,
                modifier = Modifier.fillMaxWidth().height(54.dp),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(contentColor = Color.White),
            ) { Text("Fetch it", color = Color.White, fontWeight = FontWeight.SemiBold) }
        }
    }

    if (showLocationPopup) {
        LocationChoiceDialog(
            onDefault = { applyDefaultLocation(pendingStartAction) },
            onChoose = {
                showLocationPopup = false
                ctx.chooseFolder {
                    locationMode = prefs.getString("location_mode", "default") ?: "default"
                    locationLabel = ctx.locationSummary()
                    pendingStartAction?.invoke()
                    pendingStartAction = null
                }
            },
            onDismiss = { applyDefaultLocation(pendingStartAction) },
        )
    }

    if (showRepickPrompt) {
        AlertDialog(
            onDismissRequest = { showRepickPrompt = false },
            title = { Text("Where did the folder go?", color = textColor) },
            text = {
                Text(
                    "Chonku can't reach your saved folder right now. Pick a new one in Settings, then tap Retry on the failed file.",
                    color = Muted, fontSize = 13.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showRepickPrompt = false
                    ctx.chooseFolder {
                        locationMode = prefs.getString("location_mode", "default") ?: "default"
                        locationLabel = ctx.locationSummary()
                        ctx.service("SYNC")
                    }
                }) { Text("Pick folder", color = TangerineInk) }
            },
            dismissButton = { TextButton(onClick = { showRepickPrompt = false }) { Text("Later") } },
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("Clear history?", color = textColor) },
            text = {
                Column {
                    Text(
                        "Chonku will erase local history, links, and cached transfer data from this phone. Your downloaded files stay put unless you tick the box below.",
                        color = Muted, fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth().clickable { deleteFilesWithHistory = !deleteFilesWithHistory }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = deleteFilesWithHistory, onCheckedChange = { deleteFilesWithHistory = it })
                        Spacer(Modifier.width(6.dp))
                        Text("Also delete downloaded files", color = textColor, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val snapshot = ctx.publishedPrefsSnapshot()
                    ctx.clearLocalHistory(deleteFilesWithHistory)
                    undoSnapshot = snapshot
                    showClearDialog = false
                    deleteFilesWithHistory = false
                    items = parseDownloads(ctx, emptySet())
                }) { Text("Clear", color = Red) }
            },
            dismissButton = { TextButton(onClick = { showClearDialog = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun LocationChoiceDialog(onDefault: () -> Unit, onChoose: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Where should Chonku put your files?", fontWeight = FontWeight.SemiBold) },
        text = {
            Column {
                Text("Pick a home for your downloads. Chonku will remember it, so he won't ask again.", color = Muted, fontSize = 13.sp)
                Spacer(Modifier.height(12.dp))
                SettingCard {
                    Text("Use default", fontWeight = FontWeight.SemiBold)
                    Text("Plain Downloads folder — Chonku decides.", color = Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    Button(onClick = onDefault, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(contentColor = Color.White)) { Text("Use default", color = Color.White) }
                }
                Spacer(Modifier.height(10.dp))
                SettingCard {
                    Text("Choose folder", fontWeight = FontWeight.SemiBold)
                    Text("Internal storage, SD card, or anywhere Android lets you pick.", color = Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(onClick = onChoose, modifier = Modifier.fillMaxWidth()) { Text("Choose folder") }
                }
                Spacer(Modifier.height(8.dp))
                Text("Back or dismiss = Use default.", color = Muted, fontSize = 11.sp)
            }
        },
        confirmButton = { },
        dismissButton = { },
    )
}

@Composable
private fun DownloadHistoryScreen(items: List<DownloadUi>, ctx: MainActivity, textColor: Color, onBack: () -> Unit) {
    val publication = remember { ctx.getSharedPreferences("published", 0) }
    val formatter = remember { java.text.SimpleDateFormat("dd MMM yyyy, HH:mm", java.util.Locale.getDefault()) }
    val records = items.map { d ->
        val started = publication.getLong("started_at_${d.id}", 0L)
        val finished = publication.getLong("finished_at_${d.id}", 0L)
        val date = maxOf(started, finished)
        val name = publication.getString("name_${d.id}", null) ?: d.name
        val size = publication.getLong("size_${d.id}", d.total)
        val status = when {
            d.status == "completed" && d.published -> "Done"
            d.status == "completed" && d.publicationError.isNotBlank() -> "Failed"
            d.status == "completed" -> "Saving"
            else -> plainStatus(d.status)
        }
        val location = publication.getString("location_label_${d.id}", null)
            ?: if (d.published) "Downloads" else "Not saved yet"
        val uri = publication.getString("uri_${d.id}", null)?.let(Uri::parse)
        HistoryRecord(d.id, name, size, date, status, location, d.published, uri)
    }.sortedByDescending { it.date }

    Column(Modifier.fillMaxSize()) {
        Header("YOUR PHONE", "Download history", textColor, onBack = onBack)
        if (records.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("Chonku hasn't fetched anything yet.", color = Muted, fontSize = 15.sp)
            }
        } else LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 18.dp)) {
            items(records, key = { it.id }) { rec ->
                SettingCard {
                    Text(rec.name, color = textColor, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    val dateText = if (rec.date > 0L) formatter.format(java.util.Date(rec.date)) else "Just now"
                    val sizeText = if (rec.size > 0L) bytes(rec.size) else "Size unknown"
                    Text("$sizeText  ·  $dateText", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp))
                    Text("${rec.status}  ·  ${rec.location}", color = if (rec.status == "Failed") Red else Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp))
                    if (rec.published && rec.uri != null) {
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                val type = ctx.contentResolver.getType(rec.uri) ?: "*/*"
                                try {
                                    ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(rec.uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                                } catch (_: Exception) {
                                    ctx.getSharedPreferences("events", 0).edit()
                                        .putString("need_location_repick", "Chonku can't open that file anymore. Pick a folder again in Settings.")
                                        .apply()
                                }
                            }) { Text("Open", color = TangerineInk) }
                            TextButton(onClick = {
                                val type = ctx.contentResolver.getType(rec.uri) ?: "*/*"
                                try {
                                    ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, rec.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share file"))
                                } catch (_: Exception) {
                                    ctx.getSharedPreferences("events", 0).edit()
                                        .putString("need_location_repick", "Chonku can't share that file anymore. Pick a folder again in Settings.")
                                        .apply()
                                }
                            }) { Text("Share", color = TangerineInk) }
                        }
                    }
                }
            }
        }
    }
}

private data class HistoryRecord(
    val id: String,
    val name: String,
    val size: Long,
    val date: Long,
    val status: String,
    val location: String,
    val published: Boolean,
    val uri: Uri?,
)

@Composable
private fun PageCandidateRow(link: PageLink, textColor: Color, selected: Boolean = false, onTap: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clickable(onClick = onTap)
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                RoundedCornerShape(12.dp),
            )
            .border(
                1.dp,
                if (selected) Tangerine else MaterialTheme.colorScheme.outlineVariant,
                RoundedCornerShape(12.dp),
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (selected) {
                Icon(Icons.Default.CheckCircle, "Selected", tint = TangerineInk, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(link.name, color = textColor, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f))
        }
        Text(buildString {
            append(link.typeLabel)
            if (link.size > 0) append("  ·  ${bytes(link.size)}")
            if (link.resumable) append("  ·  resumable")
        }, color = Muted, fontSize = 12.sp)
    }
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun Header(eyebrow: String, title: String, textColor: Color, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 22.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "Back", tint = Muted) }
        Column {
            Text(eyebrow, color = TangerineInk, fontSize = 10.sp)
            Text(title, color = textColor, fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun OnboardingScreen(animationsEnabled: Boolean, onContinue: () -> Unit) {
    val reducedMotion = !animationsEnabled
    Box(Modifier.fillMaxSize().background(Cream)) {
        FallingChunks(reducedMotion = reducedMotion, count = 10)
        Image(painterResource(R.drawable.paw_pattern), null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = 0.045f)
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Box(Modifier.fillMaxWidth().height(250.dp), contentAlignment = Alignment.Center) {
                val transition = rememberInfiniteTransition(label = "Chonku breathing")
                val breathing = if (reducedMotion) 1f else transition.animateFloat(1f, 1.03f, infiniteRepeatable(tween<Float>(800, easing = LinearEasing), RepeatMode.Reverse), label = "breathing").value
                Image(painterResource(R.drawable.chonku_happy), "Happy Chonku", modifier = Modifier.size(200.dp).graphicsLayer { scaleX = breathing; scaleY = breathing }, contentScale = ContentScale.Fit)
            }
            Spacer(Modifier.height(14.dp))
            Text("Meet Chonku", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Ink)
            Text(
                "Paste a direct https:// file link. Chonku fetches it in chunks, keeps what it can when a server allows resuming, and saves it to Downloads. No account, no tracking.",
                color = Muted, fontSize = 15.sp, lineHeight = 22.sp,
                modifier = Modifier.padding(top = 9.dp, bottom = 22.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Button(onClick = onContinue, modifier = Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(18.dp), colors = ButtonDefaults.buttonColors(contentColor = Color.White)) {
                Text("Let's go", color = Color.White, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun brandSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = Cream,
    checkedTrackColor = Tangerine,
    uncheckedThumbColor = Color(0xFFF2E7DA),
    uncheckedTrackColor = Color(0xFF6E6259),
)

@Composable
private fun SettingCard(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp)).border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp)).padding(16.dp), content = content)
}

private fun statusLabel(d: DownloadUi): String = when {
    d.pausedByLimit -> "Paused by Android"
    d.status == "failed" || d.error.isNotBlank() || (d.status == "completed" && d.publicationError.isNotBlank()) -> "Failed"
    d.status == "completed" && d.published -> "Done"
    d.status == "completed" -> "Finishing"
    d.stalled -> "Waiting for the server"
    d.status == "interrupted" -> "Waiting for network"
    else -> plainStatus(d.status)
}

private fun statusColor(d: DownloadUi): Color = when {
    d.status == "failed" || d.error.isNotBlank() || (d.status == "completed" && d.publicationError.isNotBlank()) -> Red
    d.status == "completed" && d.published -> Green
    d.pausedByLimit || d.stalled -> TangerineInk
    else -> TangerineInk
}

@Composable
private fun SectionHeading(title: String, textColor: Color) {
    Text(title, color = if (textColor == Ink) TangerineInk else Tangerine, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, modifier = Modifier.padding(start = 3.dp, top = 5.dp, bottom = 1.dp))
}

/** Cards enter one after another with a tiny stagger; transform/opacity only. */
@Composable
private fun StaggerEntry(index: Int, reducedMotion: Boolean, content: @Composable () -> Unit) {
    if (reducedMotion) {
        content(); return
    }
    AnimatedVisibility(
        visible = true,
        enter = fadeIn(animationSpec = tween(220, delayMillis = (index.coerceIn(0, 5)) * 55)) +
            slideInVertically(animationSpec = tween(220, delayMillis = (index.coerceIn(0, 5)) * 55)) { 12 },
    ) {
        content()
    }
}

@Composable
private fun DownloadListRow(
    d: DownloadUi,
    textColor: Color,
    reducedMotion: Boolean,
    parallaxDp: Float,
    onOpen: () -> Unit,
) {
    val isDone = d.status == "completed" && d.published
    val isFailed = d.status == "failed" || d.error.isNotBlank() || d.publicationError.isNotBlank()
    val artStatus = when {
        isFailed -> "failed"
        isDone -> "completed"
        d.status == "downloading" -> "downloading"
        d.status == "paused" -> "paused"
        d.status == "interrupted" || d.pausedByLimit -> "interrupted"
        else -> "queued"
    }
    SettingCard {
        Column(Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ChonkuCardArt(status = artStatus, reducedMotion = reducedMotion, parallaxDp = parallaxDp, size = 40.dp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(d.name, color = textColor, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
                    Text(
                        if (d.total > 0) bytes(d.total) else d.sizeText,
                        color = Muted, fontSize = 11.sp,
                    )
                }
                CompletionRing(progress = d.progress, done = isDone, reducedMotion = reducedMotion, size = 22.dp)
            }
            Spacer(Modifier.height(6.dp))
            Box(Modifier.fillMaxWidth().height(6.dp).background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(50))) {
                val fraction = if (isDone) 1f else if (isFailed) d.progress.coerceAtLeast(0.08f) else d.progress
                val barColor = if (isDone) Green else if (isFailed) Red.copy(alpha = 0.7f) else Tangerine
                Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(barColor, RoundedCornerShape(50)))
            }
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                MorphingStatusText(statusLabel(d), statusColor(d), MaterialTheme.typography.labelSmall, reducedMotion)
                Spacer(Modifier.weight(1f))
                if (isFailed) {
                    Text(plainFetchError(d.publicationError.ifBlank { d.error }), color = Red, fontSize = 11.sp, maxLines = 1)
                } else if (d.total > 0) {
                    OdometerNumber("${(d.progress * 100).toInt()}%", Muted, MaterialTheme.typography.labelSmall, reducedMotion)
                }
            }
        }
    }
}

@Composable
private fun DownloadCard(
    d: DownloadUi,
    textColor: Color,
    reducedMotion: Boolean,
    parallaxDp: Float,
    onOpen: () -> Unit,
    onAction: (String, String) -> Unit,
) {
    val artStatus = when {
        d.pausedByLimit -> "interrupted"
        d.status == "failed" || d.error.isNotBlank() || d.publicationError.isNotBlank() -> "failed"
        d.status == "completed" -> "completed"
        d.status == "downloading" -> "downloading"
        d.status == "paused" -> "paused"
        d.status == "interrupted" -> "interrupted"
        else -> "queued"
    }
    val isDone = d.status == "completed" && d.published
    val isFailed = artStatus == "failed"
    val reason = plainFetchError(d.publicationError.ifBlank { d.error })
    val glow = if (d.status == "downloading" && !reducedMotion) {
        Modifier.shadow(6.dp, RoundedCornerShape(14.dp), ambientColor = Tangerine, spotColor = Tangerine)
            .border(1.dp, Tangerine.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
    } else Modifier
    SettingCard {
        Row(Modifier.fillMaxWidth().then(glow), verticalAlignment = Alignment.CenterVertically) {
            ChonkuCardArt(status = artStatus, reducedMotion = reducedMotion, parallaxDp = parallaxDp, size = 64.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(d.name, color = textColor, fontWeight = FontWeight.Bold, maxLines = 1)
                Text(
                    if (d.total > 0) bytes(d.total) else d.sizeText,
                    color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 2.dp),
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
                    MorphingStatusText(statusLabel(d), statusColor(d), androidx.compose.ui.text.TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), reducedMotion)
                    Spacer(Modifier.width(8.dp))
                    CompletionRing(progress = d.progress, done = isDone, reducedMotion = reducedMotion, size = 20.dp)
                }
            }
            TextButton(onClick = onOpen) { Text("Details") }
        }
        if (isFailed && reason.isNotBlank()) {
            Text(reason, color = Red, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        }
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth().height(10.dp).background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(50))) {
            val barColor = when {
                isDone -> Green
                isFailed -> Red.copy(alpha = 0.7f)
                else -> Tangerine
            }
            val barFraction = when {
                isDone -> 1f
                isFailed -> d.progress.coerceAtLeast(0.08f)
                d.total > 0 -> d.progress
                else -> 0.08f
            }
            Box(Modifier.fillMaxWidth(barFraction).fillMaxHeight().background(barColor, RoundedCornerShape(50)))
            if (isDone) Text("✓", color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp))
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (isDone) {
                Text("Done  ·  ${d.sizeText}", color = Muted, fontSize = 12.sp)
            } else {
                OdometerNumber(if (d.total > 0) "${(d.progress * 100).toInt()}%" else "—", Muted, androidx.compose.ui.text.TextStyle(fontSize = 12.sp), reducedMotion)
                Text("  ·  ${d.sizeText}", color = Muted, fontSize = 12.sp)
                if (d.stalled) Text("  ·  waiting for the server", color = TangerineInk, fontSize = 12.sp)
                else if (d.speed > 0 && d.status == "downloading") {
                    Text("  ·  ", color = Muted, fontSize = 12.sp)
                    OdometerNumber("${bytes(d.speed.toLong())}/s", Muted, androidx.compose.ui.text.TextStyle(fontSize = 12.sp), reducedMotion)
                }
            }
        }
        if (isFailed || d.status == "interrupted") {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 4.dp)) {
                TextButton(onClick = { onAction(if (isFailed) "PUBLISH_RETRY" else "RESUME", d.id) }) { Text("Retry", color = TangerineInk) }
                TextButton(onClick = { onAction("CANCEL", d.id) }) { Text("Cancel", color = Red) }
            }
        } else if (!isDone) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 4.dp)) {
                TextButton(onClick = { onAction(if (d.status == "downloading") "PAUSE" else "RESUME", d.id) }) {
                    Text(if (d.status == "downloading") "Pause" else "Resume", color = TangerineInk)
                }
                TextButton(onClick = { onAction("CANCEL", d.id) }) { Text("Cancel", color = Red) }
            }
        }
    }
}

@Composable
private fun DetailsScreen(
    d: DownloadUi,
    textColor: Color,
    reducedMotion: Boolean,
    onBack: () -> Unit,
    onPauseResume: () -> Unit,
    onCancel: () -> Unit,
    onRetryPublication: () -> Unit,
    publishedUri: Uri?,
    onOpen: (Uri) -> Unit,
    onShare: (Uri) -> Unit,
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "Back", tint = Muted) }
            Text(d.name, color = textColor, fontWeight = FontWeight.Bold, fontSize = 20.sp, maxLines = 1, modifier = Modifier.weight(1f))
        }
        when (d.status) {
            "downloading" -> {
                Image(painterResource(R.drawable.chonku_eating), "Chonku eating", modifier = Modifier.size(150.dp).align(Alignment.CenterHorizontally), contentScale = ContentScale.Fit)
                ChonkuBelly(progress = d.progress, reducedMotion = reducedMotion)
            }
            "paused" -> {
                ChonkuStateArt("paused", isProbing = false, pausedByLimit = false, verifiedDone = false, reducedMotion = reducedMotion)
                Text("Paused. Chonku is loafing.", color = Muted, fontSize = 15.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
            }
            "interrupted", "failed" -> {
                ChonkuStateArt(d.status, isProbing = false, pausedByLimit = false, verifiedDone = false, reducedMotion = reducedMotion)
                Text(d.error.ifBlank { plainStatus(d.status) }, color = Red, fontSize = 14.sp, modifier = Modifier.padding(vertical = 8.dp))
                Button(onClick = onPauseResume, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(18.dp), colors = ButtonDefaults.buttonColors(contentColor = Color.White)) { Text("Resume", color = Color.White) }
            }
            "completed" -> {
                ChonkuStateArt("completed", isProbing = false, pausedByLimit = false, verifiedDone = d.published, reducedMotion = reducedMotion)
                Text(if (d.published) "Done. Full belly." else statusLabel(d), color = if (d.published) Green else statusColor(d), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.align(Alignment.CenterHorizontally))
            }
            "queued" -> ChonkuStateArt("queued", isProbing = false, pausedByLimit = d.pausedByLimit, verifiedDone = false, reducedMotion = reducedMotion)
            else -> ChonkuStateArt(d.status, isProbing = false, pausedByLimit = d.pausedByLimit, verifiedDone = false, reducedMotion = reducedMotion)
        }
        if (d.pausedByLimit) {
            Text("Android paused this transfer to keep the phone healthy. Chonku will pick it up when Wi-Fi is back.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        }
        Spacer(Modifier.height(12.dp))
        SettingCard {
            if (d.total > 0) Text("${(d.progress * 100).toInt()}%  ·  ${bytes(d.downloaded)} / ${bytes(d.total)}", color = textColor, fontWeight = FontWeight.SemiBold)
            else Text("Bytes received so far: ${bytes(d.downloaded)}", color = textColor, fontWeight = FontWeight.SemiBold)
            if (d.stalled) Text("Waiting for the server...", color = TangerineInk, modifier = Modifier.padding(top = 4.dp))
            else if (d.speed > 0) {
                Text("${bytes(d.speed.toLong())}/s", color = Muted, modifier = Modifier.padding(top = 4.dp))
                if (d.etaText.isNotBlank()) Text(d.etaText, color = Muted)
            }
        }
        if (d.total > 0) {
            Spacer(Modifier.height(14.dp))
            Text("Chunks", color = TangerineInk, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            if (d.chunks.isEmpty()) Text("No chunks yet", color = Muted, fontSize = 13.sp)
            else d.chunks.chunked(3).forEachIndexed { rowIndex, row ->
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEachIndexed { columnIndex, chunk ->
                        val index = rowIndex * 3 + columnIndex
                        val span = (chunk.end - chunk.start).coerceAtLeast(1)
                        val progress = ((chunk.current - chunk.start).toFloat() / span).coerceIn(0f, 1f)
                        Box(Modifier.weight(1f).height(42.dp).background(MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))) {
                            if (progress > 0f) Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(Tangerine, RoundedCornerShape(12.dp)))
                            Text(if (progress >= 1f) "✓" else "${index + 1}", color = if (progress >= 1f) Color.White else textColor, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.Center))
                        }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        if (d.status == "completed") {
            if (d.publicationError.isNotBlank()) {
                Text(d.publicationError, color = Red, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
                TextButton(onClick = onRetryPublication) { Text("Retry publication", color = TangerineInk) }
            }
            if (publishedUri != null && d.published) Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { onOpen(publishedUri) }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(contentColor = Color.White)) { Text("Open", color = Color.White) }
                OutlinedButton(onClick = { onShare(publishedUri) }, modifier = Modifier.weight(1f)) { Text("Share") }
            } else if (!d.published) {
                Text("File is still being saved to Downloads.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
            } else {
                Text("Published file location is unavailable.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
            }
        } else if (d.status != "cancelled" && d.status != "failed" && d.status != "interrupted") {
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onPauseResume, modifier = Modifier.weight(1f)) { Text(if (d.status == "downloading") "Pause" else "Resume") }
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text("Cancel", color = Red) }
            }
        } else if (d.status == "failed" || d.status == "interrupted") {
            OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("Cancel", color = Red) }
        }
        Spacer(Modifier.height(20.dp))
    }
}
