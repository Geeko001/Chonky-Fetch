package com.dm.app

import android.app.*
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.StatFs
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Runs native transfers while Android permits a dataSync foreground service. */
class DownloadService : Service() {
    private val channel = "dm_downloads"
    private val pending = AtomicInteger(0)
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 1000) } }
    override fun onCreate() { super.onCreate(); NativeEngine.init(filesDir.absolutePath); createChannel(); handler.post(tick) }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(12, notification("Managing transfers", 0))
        when (intent?.action) {
            "ADD" -> {
                val url = intent.getStringExtra("url").orEmpty()
                val requestedName = intent.getStringExtra("name").orEmpty()
                val name = requestedName.ifBlank { url.substringAfterLast('/').substringBefore('?').ifBlank { "download" } }
                pending.incrementAndGet()
                Thread { addTransfer(url, name);pending.decrementAndGet();handler.post { refresh() } }.start()
            }
            "PAUSE" -> NativeEngine.pause(intent.getStringExtra("id").orEmpty())
            "RESUME" -> { pending.incrementAndGet();NativeEngine.resume(intent.getStringExtra("id").orEmpty());handler.postDelayed({pending.decrementAndGet();refresh()},1000) }
            "CANCEL" -> NativeEngine.cancel(intent.getStringExtra("id").orEmpty())
            "CLEAR" -> NativeEngine.clearFinished()
            "RESET" -> { getSharedPreferences("prefs", MODE_PRIVATE).edit().clear().apply() }
        }
        refresh()
        return START_STICKY
    }
    private fun addTransfer(url: String, name: String) {
        try {
            val settings = getSharedPreferences("prefs", MODE_PRIVATE)
            val available = StatFs(filesDir.absolutePath).availableBytes
            val probe = JSONObject(NativeEngine.probe(url))
            val size = probe.optLong("size")
            if (!probe.optBoolean("ok")) getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", probe.optString("error")).apply()
            else if (size > 0 && available < size + 16L * 1024 * 1024) getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", "Not enough free app storage for this download").apply()
            else {
                val created = JSONObject(NativeEngine.create(url, name, settings.getInt("workers", 4), settings.getBoolean("resumable", true)))
                if (created.optBoolean("ok")) NativeEngine.start(created.getString("id"))
                else getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", created.optString("error")).apply()
            }
        } catch (e: Exception) { getSharedPreferences("events", MODE_PRIVATE).edit().putString("error", e.message ?: "Download could not be created").apply() }
    }
    private fun refresh() {
        try {
            val all = JSONArray(NativeEngine.list()); var active = 0; var total = 0L; var done = 0L
            for (i in 0 until all.length()) { val x = all.getJSONObject(i); if (x.optString("status") == "downloading") { active++; total += x.optLong("total"); done += x.optLong("downloaded") }; if (x.optString("status") == "completed") publish(x) }
            if (active > 0 || pending.get() > 0) startForeground(12, notification(if(active>0)"$active active transfer${if(active==1) "" else "s"}" else "Preparing transfer", if(total>0)(done*100/total).toInt() else 0))
            else { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        } catch (_: Exception) { }
    }
    private fun publish(item: JSONObject) {
        val id=item.optString("id"); val prefs=getSharedPreferences("published", MODE_PRIVATE)
        if (prefs.getBoolean(id,false)) return
        try {
            val source=File(filesDir,"$id/payload.part"); if(!source.exists()) return
            val name=item.optString("name","download").ifBlank { "download" }
            val values=ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME,name);put(MediaStore.Downloads.MIME_TYPE,"application/octet-stream");put(MediaStore.Downloads.IS_PENDING,1) }
            val uri=contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values) ?: return
            contentResolver.openOutputStream(uri)?.use { out -> source.inputStream().use { it.copyTo(out) } }
            values.clear();values.put(MediaStore.Downloads.IS_PENDING,0);contentResolver.update(uri,values,null,null)
            prefs.edit().putBoolean(id,true).apply()
        } catch (_: Exception) { }
    }
    private fun createChannel() { if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(channel,"Downloads",NotificationManager.IMPORTANCE_LOW)) }
    private fun notification(text:String,progress:Int):Notification {
        val intent=packageManager.getLaunchIntentForPackage(packageName)
        val pending=PendingIntent.getActivity(this,0,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this,channel).setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle(getString(R.string.app_name)).setContentText(text).setContentIntent(pending).setOngoing(true).setProgress(100,progress,false).build()
    }
    override fun onTaskRemoved(rootIntent: Intent?) { NativeEngine.shutdown(); stopSelf(); super.onTaskRemoved(rootIntent) }
    override fun onTimeout(startId: Int, fgsType: Int) { NativeEngine.shutdown(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId) }
    override fun onDestroy() { handler.removeCallbacks(tick); NativeEngine.shutdown(); super.onDestroy() }
}
