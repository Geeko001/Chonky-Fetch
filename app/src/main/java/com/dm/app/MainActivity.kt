package com.dm.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private val Canvas = Color(0xFF10131A)
private val Panel = Color(0xFF191C22)
private val PanelHigh = Color(0xFF272A31)
private val Ink = Color(0xFFE1E2EB)
private val Muted = Color(0xFF9AA8B2)
private val Cyan = Color(0xFF38BDF8)
private val Green = Color(0xFF4EDEA3)
private val Amber = Color(0xFFF59E0B)
private val Red = Color(0xFFFF6B6B)

data class ChunkUi(val start:Long,val end:Long,val current:Long,val checkpoints:List<Boolean>)
data class DownloadUi(val id:String,val name:String,val url:String,val total:Long,val downloaded:Long,val speed:Double,val status:String,val error:String,val chunks:List<ChunkUi>,val published:Boolean,val publicationError:String) {
    val progress get()=if(total>0)(downloaded.toFloat()/total).coerceIn(0f,1f) else 0f
    val sizeText get()=if(total>0)"${bytes(downloaded)} / ${bytes(total)}" else "${bytes(downloaded)} downloaded · size unknown"
}
private fun parseDownloads(context:Context): List<DownloadUi> = try {
    val publication=context.getSharedPreferences("published",0)
    val arr=JSONArray(NativeEngine.list());(0 until arr.length()).map { i -> val x=arr.getJSONObject(i);val id=x.optString("id");val ca=x.optJSONArray("chunks")?:JSONArray();DownloadUi(id,x.optString("name"),x.optString("url"),x.optLong("total"),x.optLong("downloaded"),x.optDouble("speed"),x.optString("status"),x.optString("error"),(0 until ca.length()).map { k->val c=ca.getJSONObject(k);val cp=c.optJSONArray("checkpoints")?:JSONArray();ChunkUi(c.optLong("start"),c.optLong("end"),c.optLong("current"),(0 until cp.length()).map { cp.optBoolean(it) })},publication.getBoolean("done_$id",false),publication.getString("error_$id","").orEmpty()) }
} catch (_:Exception) { emptyList() }
private fun bytes(n:Long):String { if(n<0)return "—";val u=arrayOf("B","KB","MB","GB","TB");var v=n.toDouble();var i=0;while(v>=1024&&i<u.lastIndex){v/=1024;i++};return "%.1f %s".format(v,u[i]) }

class MainActivity : ComponentActivity() {
    private val permission=registerForActivityResult(ActivityResultContracts.RequestPermission()){}
    internal var sharedUrl by mutableStateOf("")
        private set

    override fun onCreate(savedInstanceState:Bundle?) { super.onCreate(savedInstanceState); if(Build.VERSION.SDK_INT>=33)permission.launch(Manifest.permission.POST_NOTIFICATIONS) else if(Build.VERSION.SDK_INT in 23..28)permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        sharedUrl = extractSharedUrl(intent)
        lifecycleScope.launch(Dispatchers.IO) { try { NativeEngine.init(filesDir.absolutePath); val list=JSONArray(NativeEngine.list());for(i in 0 until list.length()){val d=list.getJSONObject(i);if(d.optString("status")=="interrupted"&&getSharedPreferences("prefs",0).getBoolean("resumable",true)){val intent=Intent(this@MainActivity,DownloadService::class.java).setAction("RESUME").putExtra("id",d.optString("id"));if(Build.VERSION.SDK_INT>=26)startForegroundService(intent) else startService(intent)}} } catch (_:Exception){} }
        setContent { MaterialTheme(colorScheme=darkColorScheme(primary=Cyan,background=Canvas,surface=Panel,onSurface=Ink,secondary=Green,error=Red)) { AppUi(this) } }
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

@Composable private fun AppUi(activity:MainActivity) {
    val ctx=activity
    val prefs=remember { ctx.getSharedPreferences("prefs",0) }
    var screen by remember { mutableStateOf("Downloads") };var selectedId by remember { mutableStateOf("") }
    var items by remember { mutableStateOf(parseDownloads(ctx)) };var eventError by remember { mutableStateOf("") };var url by remember { mutableStateOf("") };var filename by remember { mutableStateOf("") };var hint by remember { mutableStateOf("") };var nameNote by remember { mutableStateOf("") };var probedMime by remember { mutableStateOf("") };var probedServerName by remember { mutableStateOf("") };var probeBusy by remember { mutableStateOf(false) }
    var resumable by remember { mutableStateOf(prefs.getBoolean("resumable",true)) };var workers by remember { mutableIntStateOf(prefs.getInt("workers",4)) }
    LaunchedEffect(Unit) { while(true) { items=parseDownloads(ctx);eventError=prefs.let{ctx.getSharedPreferences("events",0).getString("error","").orEmpty()};delay(1000) } }
    LaunchedEffect(activity.sharedUrl) {
        if (activity.sharedUrl.isNotBlank()) {
            url = activity.sharedUrl
            filename = ""
            hint = "Shared URL received. Probe it to inspect the direct resource before downloading."
            screen = "Add"
            activity.clearSharedUrl()
        }
    }
    val selected=items.firstOrNull{it.id==selectedId}
    fun service(action:String,id:String="",u:String="",n:String="") { val i=Intent(ctx,DownloadService::class.java).setAction(action).putExtra("id",id).putExtra("url",u).putExtra("name",n); if(Build.VERSION.SDK_INT>=26)ctx.startForegroundService(i) else ctx.startService(i) }
    Scaffold(containerColor=Canvas,bottomBar={ if(screen!="Details") NavigationBar(containerColor=Panel) { listOf("Downloads","Add","Settings").forEach { label->NavigationBarItem(selected=screen==label,onClick={screen=label},icon={Icon(when(label){"Downloads"->Icons.Default.Download;"Add"->Icons.Default.Add;else->Icons.Default.Settings},null)},label={Text(label)}) } } }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(horizontal=18.dp)) {
            when(screen) {
                "Downloads" -> {
                    Row(Modifier.fillMaxWidth().padding(top=22.dp,bottom=16.dp),verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f)){Text("xDM / TRANSFERS",color=Cyan,fontSize=11.sp,fontFamily=FontFamily.Monospace);Text("XpressDownloadManager",fontSize=20.sp,fontWeight=FontWeight.SemiBold,maxLines=1)};IconButton(onClick={screen="Settings"}){Icon(Icons.Default.Settings,"Settings",tint=Muted)};IconButton(onClick={screen="Add"}){Icon(Icons.Default.Add,"Add download",tint=Cyan)} }
                    Row(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(10.dp)).padding(13.dp),verticalAlignment=Alignment.CenterVertically){Icon(Icons.Default.Sync,"Background sync",tint=Green);Spacer(Modifier.width(10.dp));Text(if(items.any{it.status=="downloading"})"BACKGROUND SYNC ACTIVE" else "BACKGROUND SYNC READY",color=Muted,fontSize=12.sp,fontFamily=FontFamily.Monospace)}
                    if(eventError.isNotBlank()){Spacer(Modifier.height(8.dp));Row(Modifier.fillMaxWidth().background(Color(0xFF351C20),RoundedCornerShape(8.dp)).padding(10.dp),verticalAlignment=Alignment.CenterVertically){Text(eventError,color=Red,fontSize=12.sp,modifier=Modifier.weight(1f));IconButton(onClick={ctx.getSharedPreferences("events",0).edit().remove("error").apply();eventError=""}){Icon(Icons.Default.Close,"Dismiss",tint=Red)}}}
                    Spacer(Modifier.height(14.dp));if(items.isEmpty()) Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){Column(horizontalAlignment=Alignment.CenterHorizontally){Icon(Icons.Default.DownloadForOffline,null,tint=Muted,modifier=Modifier.size(48.dp));Text("No downloads yet",color=Ink,fontSize=18.sp);Text("Add a URL to start a transfer",color=Muted)}} else LazyColumn(verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(bottom=18.dp)){items(items,key={it.id}){d->DownloadCard(d,onOpen={selectedId=d.id;screen="Details"},onAction={a->service(a,d.id)})}}
                }
                "Add" -> {
                    Header("ADD DOWNLOAD","New transfer",onBack={screen="Downloads"});Text("SOURCE URL",style=labelStyle(),color=Muted);Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value=url,onValueChange={url=it;hint="";probedMime="";probedServerName="";nameNote=""},modifier=Modifier.fillMaxWidth(),placeholder={Text("https://example.com/file.zip",color=Muted)},singleLine=true,trailingIcon={Row{IconButton(onClick={val clip=ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager;url=clip.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty();probedMime="";nameNote=""}){Icon(Icons.Default.ContentPaste,"Paste")};IconButton(onClick={url="";probedMime="";nameNote=""}){Icon(Icons.Default.Close,"Clear")}}})
                    Spacer(Modifier.height(12.dp));OutlinedTextField(value=filename,onValueChange={value->if(probedMime.isBlank()){filename=value}else{val decision=chooseDownloadName(value,probedServerName,"download",probedMime);filename=decision.name;nameNote=decision.warning.orEmpty()}},modifier=Modifier.fillMaxWidth(),label={Text("File name (extension locked to detected type)")},singleLine=true)
                    Spacer(Modifier.height(14.dp));OutlinedButton(onClick={activity.lifecycleScope.launch {
                        when (val source=SourceAdapterRegistry.resolve(url)) {
                            is SourceDecision.DirectHttp -> {
                                probeBusy=true
                                val probeResult=withContext(Dispatchers.IO){try{JSONObject(NativeEngine.probe(source.url))}catch(e:Exception){JSONObject().put("ok",false).put("error",e.message?:"Probe failed")}}
                                if(probeResult.optBoolean("ok")){val mime=probeResult.optString("content_type").ifBlank{"application/octet-stream"};val serverName=probeResult.optString("filename");val finalUrl=probeResult.optString("final_url",source.url);val fallback=Uri.parse(finalUrl).lastPathSegment?.takeIf{it.isNotBlank()}?:"download";val decision=chooseDownloadName(filename,serverName,fallback,mime);probedMime=mime;probedServerName=serverName;filename=decision.name;nameNote=decision.warning.orEmpty();hint="${decision.typeLabel} · ${bytes(probeResult.optLong("size"))} · ${if(probeResult.optBoolean("ranges"))"byte ranges supported" else "single stream"}"}else{hint=probeResult.optString("error")}
                                probeBusy=false
                            }
                            is SourceDecision.UnsupportedPage -> hint=source.message
                            is SourceDecision.InvalidUrl -> hint=source.message
                        }
                    }},modifier=Modifier.fillMaxWidth().height(48.dp)){Text(if(probeBusy)"Checking endpoint…" else "Probe URL")}
                    if(hint.isNotBlank()){Spacer(Modifier.height(12.dp));Text(hint,color=if(hint.contains("valid")||hint.contains("refused")||hint.contains("404"))Red else Green,fontSize=13.sp)}
                    if(nameNote.isNotBlank()){Spacer(Modifier.height(6.dp));Text(nameNote,color=Amber,fontSize=12.sp)}
                    Spacer(Modifier.weight(1f));Button(onClick={when(val source=SourceAdapterRegistry.resolve(url)){is SourceDecision.DirectHttp->{if(probedMime.isBlank()){hint="Probe the URL first so xDM can lock the real file type and extension."}else{service("ADD",u=source.url,n=filename);screen="Downloads"}};is SourceDecision.UnsupportedPage->hint=source.message;is SourceDecision.InvalidUrl->hint=source.message}},modifier=Modifier.fillMaxWidth().height(54.dp),shape=RoundedCornerShape(10.dp)){Icon(Icons.Default.Download,null);Spacer(Modifier.width(8.dp));Text("Start Download",fontWeight=FontWeight.SemiBold)};Spacer(Modifier.height(20.dp))
                }
                "Settings" -> {
                    Header("PREFERENCES","Settings",onBack={screen="Downloads"});SettingCard { Row(verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f)){Text("Resumable Downloads",fontWeight=FontWeight.SemiBold);Text(if(resumable)"Resume from saved 25% chunk checkpoints" else "Retry starts every chunk at byte 0",color=Muted,fontSize=12.sp)};Switch(resumable,{resumable=it;prefs.edit().putBoolean("resumable",it).apply()})} }
                    Spacer(Modifier.height(14.dp));SettingCard{Text("Max Parallel Workers",fontWeight=FontWeight.SemiBold);Text("Active HTTP range workers · 1–8",color=Muted,fontSize=12.sp);Row(Modifier.fillMaxWidth().padding(top=14.dp),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){IconButton(onClick={workers=(workers-1).coerceAtLeast(1);prefs.edit().putInt("workers",workers).apply()}){Icon(Icons.Default.Remove,"Fewer workers")};Text("$workers",color=Cyan,fontSize=24.sp,fontFamily=FontFamily.Monospace);IconButton(onClick={workers=(workers+1).coerceAtMost(8);prefs.edit().putInt("workers",workers).apply()}){Icon(Icons.Default.Add,"More workers")}} }
                    Spacer(Modifier.height(22.dp));OutlinedButton(onClick={service("CLEAR");items=parseDownloads(ctx)},modifier=Modifier.fillMaxWidth()){Text("Clear Completed & Failed Items")};Spacer(Modifier.height(10.dp));OutlinedButton(onClick={service("RESET");resumable=true;workers=4},modifier=Modifier.fillMaxWidth()){Text("Reset v0.1 Preferences")}
                }
                "Details" -> {
                    Header("TRANSFER DETAILS",selected?.name?:"Download",onBack={screen="Downloads"});if(selected==null)Text("Transfer is no longer available",color=Muted) else {
                        if(selected.status!="completed")Row(horizontalArrangement=Arrangement.spacedBy(10.dp)){
                            if(selected.status!="cancelled")OutlinedButton(onClick={service(if(selected.status=="downloading")"PAUSE" else "RESUME",selected.id)}){Text(when(selected.status){"downloading"->"Pause";"failed"->"Retry";else->"Resume"})}
                            if(selected.status!="cancelled")OutlinedButton(onClick={service("CANCEL",selected.id)}){Text("Cancel",color=Red)}
                        }
                        if(selected.status=="completed"&&selected.publicationError.isNotBlank())OutlinedButton(onClick={service("RESUME",selected.id)}){Text("Retry publication")}
                        Spacer(Modifier.height(16.dp));SettingCard{Text(statusLabel(selected),color=statusColor(selected),fontFamily=FontFamily.Monospace);Text(selected.sizeText,fontFamily=FontFamily.Monospace,fontSize=20.sp);if(selected.status=="downloading"&&selected.total<=0)LinearProgressIndicator(modifier=Modifier.fillMaxWidth());Text("${if(selected.total>0)"${(selected.progress*100).toInt()}%  ·  " else ""}${bytes(selected.speed.toLong())}/s",color=Muted);if(selected.error.isNotBlank())Text(selected.error,color=Red);if(selected.publicationError.isNotBlank())Text("Publication: ${selected.publicationError}",color=Red)}
                        if(selected.total>0){Spacer(Modifier.height(18.dp));Text("CHUNK BREAKDOWN",style=labelStyle(),color=Cyan);Spacer(Modifier.height(8.dp));LazyColumn(verticalArrangement=Arrangement.spacedBy(10.dp)){items(selected.chunks.size){i->val c=selected.chunks[i];SettingCard{Text("CHUNK ${i+1}  ·  ${bytes(c.start)} — ${bytes(c.end)}",fontFamily=FontFamily.Monospace,fontSize=12.sp);Spacer(Modifier.height(10.dp));Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){listOf("25%","50%","75%","100%").forEachIndexed{j,label->val done=c.checkpoints.getOrElse(j){false};Text("${if(done)"✓ " else "○ "}$label",fontSize=11.sp,color=if(done)Green else Muted)}};Text("Current byte: ${c.current}",color=Muted,fontSize=11.sp)} }}}else Text("${bytes(selected.downloaded)} received so far; total size unknown",color=Muted)
                    }
                }
            }
        }
    }
}

@Composable private fun Header(eyebrow:String,title:String,onBack:()->Unit){Row(Modifier.fillMaxWidth().padding(top=20.dp,bottom=22.dp),verticalAlignment=Alignment.CenterVertically){IconButton(onClick=onBack){Icon(Icons.Default.ArrowBack,"Back",tint=Muted)};Column{Text(eyebrow,color=Cyan,fontFamily=FontFamily.Monospace,fontSize=10.sp);Text(title,color=Ink,fontSize=23.sp,fontWeight=FontWeight.SemiBold)}}}
@Composable private fun labelStyle()=MaterialTheme.typography.labelMedium.copy(fontFamily=FontFamily.Monospace,letterSpacing=1.sp)
@Composable private fun SettingCard(content:@Composable ColumnScope.()->Unit){Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(14.dp)).border(1.dp,PanelHigh,RoundedCornerShape(14.dp)).padding(16.dp),content=content)}
private fun statusLabel(d:DownloadUi)=when{d.status=="completed"&&!d.published&&d.publicationError.isNotBlank()->"PUBLICATION FAILED";d.status=="completed"&&!d.published->"PUBLISHING";d.error.contains("404")->"404 / EXPIRED";else->d.status.uppercase()}
private fun statusColor(d:DownloadUi)=when{d.status=="completed"&&!d.published&&d.publicationError.isNotBlank()->Red;d.status=="completed"&&!d.published->Amber;d.status=="completed"->Green;d.status=="failed"->Red;d.status=="downloading"->Cyan;else->Amber}
@Composable private fun DownloadCard(d:DownloadUi,onOpen:()->Unit,onAction:(String)->Unit){SettingCard{
    Row(verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f).clickable(onClick=onOpen)){Text(d.name,color=Ink,fontWeight=FontWeight.SemiBold,maxLines=1);Text(statusLabel(d),color=if(d.error.contains("404"))Red else statusColor(d),fontSize=10.sp,fontFamily=FontFamily.Monospace)};IconButton(onClick=onOpen){Icon(Icons.Default.ChevronRight,"Details",tint=Muted)}}
    Spacer(Modifier.height(11.dp));if(d.total>0&&d.chunks.isNotEmpty())Row(Modifier.fillMaxWidth().height(8.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)){d.chunks.forEach{c->val span=(c.end-c.start+1).coerceAtLeast(1);val p=((c.current-c.start).toFloat()/span).coerceIn(0f,1f);val color=when{p>=1f->Green;p>0f->Cyan;else->PanelHigh};Box(Modifier.weight(1f).fillMaxHeight().background(color,RoundedCornerShape(3.dp)))}}else if(d.status=="downloading")LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
    Spacer(Modifier.height(9.dp));Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){Text("${if(d.total>0)"${(d.progress*100).toInt()}% · " else ""}${d.sizeText}",fontFamily=FontFamily.Monospace,fontSize=11.sp,color=Muted);Text(if(d.status=="downloading")"${bytes(d.speed.toLong())}/s" else "",fontFamily=FontFamily.Monospace,fontSize=11.sp,color=Cyan)}
    if(d.error.isNotBlank())Text(d.error,color=Red,fontSize=12.sp,modifier=Modifier.padding(top=6.dp))
    if(d.status!="completed"&&d.status!="cancelled")Row(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically){Text(if(d.total>0)"${d.chunks.size} chunks" else "stream",fontFamily=FontFamily.Monospace,fontSize=10.sp,color=Muted);TextButton(onClick={onAction(if(d.status=="downloading")"PAUSE" else "RESUME")}){Text(if(d.status=="downloading")"Pause" else if(d.status=="failed")"Retry" else "Resume")};TextButton(onClick={onAction("CANCEL")}){Text("Cancel",color=Red)};Spacer(Modifier.weight(1f));TextButton(onClick=onOpen){Text("Details")}} else Row(horizontalArrangement=Arrangement.End){if(d.status=="completed"&&!d.published&&d.publicationError.isNotBlank())TextButton(onClick={onAction("RESUME")}){Text("Retry publication")};TextButton(onClick=onOpen){Text("Details")}}
} }
