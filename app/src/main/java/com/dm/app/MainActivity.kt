package com.dm.app

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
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

private val Cream = Color(0xFFFFF7EC)
private val CardWhite = Color(0xFFFFFFFF)
private val DarkCanvas = Color(0xFF1E1811)
private val DarkCard = Color(0xFF2A2118)
private val Ink = Color(0xFF2B2118)
private val Muted = Color(0xFF8A7B6B)
private val Tangerine = Color(0xFFFF7A1A)
private val Green = Color(0xFF5FA860)
private val Red = Color(0xFFE0524D)

data class ChunkUi(val start:Long,val end:Long,val current:Long,val checkpoints:List<Boolean>)
data class DownloadUi(val id:String,val name:String,val url:String,val total:Long,val downloaded:Long,val speed:Double,val status:String,val error:String,val chunks:List<ChunkUi>,val published:Boolean,val publicationError:String) {
    val progress get()=if(total>0)(downloaded.toFloat()/total).coerceIn(0f,1f) else 0f
    val etaText get()=if(speed>0&&total>downloaded)eta(total-downloaded,speed) else ""
    val sizeText get()=if(total>0)"${bytes(downloaded)} / ${bytes(total)}" else "${bytes(downloaded)} downloaded · size unknown"
}
private fun parseDownloads(context:Context): List<DownloadUi> = try {
    val publication=context.getSharedPreferences("published",0)
    val arr=JSONArray(NativeEngine.list());(0 until arr.length()).map { i -> val x=arr.getJSONObject(i);val id=x.optString("id");val ca=x.optJSONArray("chunks")?:JSONArray();DownloadUi(id,x.optString("name"),x.optString("url"),x.optLong("total"),x.optLong("downloaded"),x.optDouble("speed"),x.optString("status"),x.optString("error"),(0 until ca.length()).map { k->val c=ca.getJSONObject(k);val cp=c.optJSONArray("checkpoints")?:JSONArray();ChunkUi(c.optLong("start"),c.optLong("end"),c.optLong("current"),(0 until cp.length()).map { cp.optBoolean(it) })},publication.getBoolean("done_$id",false),publication.getString("error_$id","").orEmpty()) }
} catch (_:Exception) { emptyList() }
private fun bytes(n:Long):String { if(n<0)return "—";val u=arrayOf("B","KB","MB","GB","TB");var v=n.toDouble();var i=0;while(v>=1024&&i<u.lastIndex){v/=1024;i++};return "%.1f %s".format(v,u[i]) }

private fun eta(remaining:Long,speed:Double):String { val seconds=(remaining/speed).toLong().coerceAtLeast(0);return when { seconds<60->"${seconds}s left";seconds<3600->"${seconds/60}m left";else->"${seconds/3600}h ${seconds%3600/60}m left" } }
private fun plainStatus(status:String):String=when(status.lowercase()){ "downloading"->"Fetching";"queued"->"Queued";"paused"->"Paused";"interrupted"->"Interrupted";"completed"->"Done";"failed"->"Failed";"cancelled"->"Cancelled";else->status.replaceFirstChar{it.uppercase()} }

class MainActivity : ComponentActivity() {
    private var openSettingsAfterNotificationPermission=false
    private val permission=registerForActivityResult(ActivityResultContracts.RequestPermission()){
        if(openSettingsAfterNotificationPermission){openSettingsAfterNotificationPermission=false;showNotificationSettings()}
    }
    internal var sharedUrl by mutableStateOf("")
        private set

    override fun onCreate(savedInstanceState:Bundle?) { super.onCreate(savedInstanceState)
        sharedUrl = extractSharedUrl(intent)
        lifecycleScope.launch(Dispatchers.IO) { try { NativeEngine.init(filesDir.absolutePath); val list=JSONArray(NativeEngine.list());for(i in 0 until list.length()){val d=list.getJSONObject(i);if(d.optString("status")=="interrupted"&&getSharedPreferences("prefs",0).getBoolean("resumable",true)){val intent=Intent(this@MainActivity,DownloadService::class.java).setAction("RESUME").putExtra("id",d.optString("id"));if(Build.VERSION.SDK_INT>=26)startForegroundService(intent) else startService(intent)}} } catch (_:Exception){} }
        setContent { val appPrefs=remember{getSharedPreferences("prefs",0)};var themeChoice by remember{mutableStateOf(appPrefs.getString("theme","System")?:"System")};val dark=when(themeChoice){"Light"->false;"Dark"->true;else->isSystemInDarkTheme()};val canvas=if(dark)DarkCanvas else Cream;val card=if(dark)DarkCard else CardWhite;val text=if(dark)Cream else Ink;MaterialTheme(colorScheme=if(dark)darkColorScheme(primary=Tangerine,background=canvas,surface=card,onSurface=text,secondary=Green,error=Red)else lightColorScheme(primary=Tangerine,background=canvas,surface=card,onSurface=text,secondary=Green,error=Red)){AppUi(this,canvas,card,text,themeChoice){choice->themeChoice=choice;appPrefs.edit().putString("theme",choice).apply()}} }
    }

    internal fun requestOnboardingPermission(){if(Build.VERSION.SDK_INT>=33)permission.launch(Manifest.permission.POST_NOTIFICATIONS)else if(Build.VERSION.SDK_INT in 23..28)permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)}
    internal fun openNotificationSettings(){if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED){openSettingsAfterNotificationPermission=true;permission.launch(Manifest.permission.POST_NOTIFICATIONS)}else showNotificationSettings()}
    private fun showNotificationSettings(){startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,packageName))}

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
@Composable private fun AppUi(activity:MainActivity,canvas:Color,card:Color,textColor:Color,themeChoice:String,onThemeChoiceChange:(String)->Unit) {
    val ctx=activity
    val prefs=remember { ctx.getSharedPreferences("prefs",0) }
    val onboardingPrefs=remember{ctx.getSharedPreferences("onboarding",0)}
    var onboardingComplete by remember{mutableStateOf(onboardingPrefs.getBoolean("complete",false))}
    var screen by remember { mutableStateOf(if(onboardingComplete)"Downloads" else "Onboarding") };var selectedId by remember { mutableStateOf("") };var pasteLink by remember { mutableStateOf("") };var showAddSheet by remember { mutableStateOf(activity.sharedUrl.isNotBlank()&&onboardingComplete) }
    var items by remember { mutableStateOf(parseDownloads(ctx)) };var eventError by remember { mutableStateOf("") };var url by remember { mutableStateOf(activity.sharedUrl) };var filename by remember { mutableStateOf("") };var hint by remember { mutableStateOf("") };var nameNote by remember { mutableStateOf("") };var probedMime by remember { mutableStateOf("") };var probedServerName by remember { mutableStateOf("") };var probeBusy by remember { mutableStateOf(false) };var probeOk by remember { mutableStateOf(false) };var probeTypeLabel by remember { mutableStateOf("") };var probeSize by remember { mutableLongStateOf(0L) };var probeRanges by remember { mutableStateOf(false) };var unsupportedMessage by remember { mutableStateOf("") };var invalidMessage by remember { mutableStateOf("") }
    var resumable by remember { mutableStateOf(prefs.getBoolean("resumable",true)) };var workers by remember { mutableIntStateOf(prefs.getInt("workers",4)) }
    var notificationsEnabled by remember{mutableStateOf(ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled())}
    val animationsEnabled=try{Settings.Global.getFloat(ctx.contentResolver,Settings.Global.ANIMATOR_DURATION_SCALE,1f)>0f}catch(_:Exception){true}
    LaunchedEffect(Unit) { while(true) { items=parseDownloads(ctx);eventError=prefs.let{ctx.getSharedPreferences("events",0).getString("error","").orEmpty()};delay(1000) } }
    LaunchedEffect(activity.sharedUrl,onboardingComplete) {
        if (activity.sharedUrl.isNotBlank()&&onboardingComplete) {
            url = activity.sharedUrl
            filename = ""
            hint = ""
            probeBusy=false;probeOk=false;probedMime="";probeTypeLabel="";unsupportedMessage="";invalidMessage="";showAddSheet=true;screen="Downloads"
            activity.clearSharedUrl()
        }
    }
    LaunchedEffect(screen){if(screen=="Settings")while(true){notificationsEnabled=ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled();delay(1000)}}
    val selected=items.firstOrNull{it.id==selectedId}
    fun service(action:String,id:String="",u:String="",n:String="") { val i=Intent(ctx,DownloadService::class.java).setAction(action).putExtra("id",id).putExtra("url",u).putExtra("name",n); if(Build.VERSION.SDK_INT>=26)ctx.startForegroundService(i) else ctx.startService(i) }
    suspend fun probeLink() {
        val requested=url.trim()
        if(requested.isBlank()){probeOk=false;invalidMessage="Paste a direct file link";return}
        probeBusy=true;probeOk=false;hint="";unsupportedMessage="";invalidMessage=""
        when(val source=SourceAdapterRegistry.resolve(requested)){
            is SourceDecision.DirectHttp->{
                val result=withContext(Dispatchers.IO){try{JSONObject(NativeEngine.probe(source.url))}catch(e:Exception){JSONObject().put("ok",false).put("error",e.message?:"Probe failed")}}
                if(url.trim()!=requested){probeBusy=false;return}
                if(result.optBoolean("ok")){
                    val mime=result.optString("content_type").ifBlank{"application/octet-stream"};val serverName=result.optString("filename");val finalUrl=result.optString("final_url",source.url);val fallback=Uri.parse(finalUrl).lastPathSegment?.takeIf{it.isNotBlank()}?:"download";val decision=chooseDownloadName(filename,serverName,fallback,mime)
                    probedMime=mime;probedServerName=serverName;filename=decision.name;nameNote=decision.warning.orEmpty();probeTypeLabel=decision.typeLabel;probeSize=result.optLong("size");probeRanges=result.optBoolean("ranges");probeOk=true
                }else{hint=result.optString("error").ifBlank{"Link check failed"}}
            }
            is SourceDecision.UnsupportedPage->unsupportedMessage=source.message.replace("xDM","ChonkyFetch")
            is SourceDecision.InvalidUrl->invalidMessage=source.message
        }
        probeBusy=false
    }
    LaunchedEffect(url,showAddSheet){if(showAddSheet&&url.isNotBlank()){delay(600);probeLink()}}
    fun openAdd(withText:String=url) { url=withText;filename="";hint="";nameNote="";probedMime="";probedServerName="";probeTypeLabel="";probeOk=false;probeSize=0L;probeRanges=false;probeBusy=false;unsupportedMessage="";invalidMessage="";showAddSheet=true;screen="Downloads" }
    fun finishOnboarding(allowNotifications:Boolean){onboardingPrefs.edit().putBoolean("complete",true).apply();onboardingComplete=true;screen="Downloads";if(allowNotifications)activity.requestOnboardingPermission()}
    Scaffold(containerColor=canvas,
        floatingActionButton={if(screen=="Downloads"||screen=="Settings") FloatingActionButton(onClick={openAdd()},containerColor=Tangerine,contentColor=Color.White){Icon(Icons.Default.Add,"Fetch a file")}},
        bottomBar={ if(screen!="Details"&&screen!="Onboarding") NavigationBar(containerColor=card) { listOf("Downloads","Settings").forEach { label->NavigationBarItem(selected=screen==label,onClick={screen=label},icon={Icon(if(label=="Downloads")Icons.Default.Download else Icons.Default.Settings,null)},label={Text(label)}) } } }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(horizontal=18.dp)) {
            when(screen) {
                "Onboarding" -> OnboardingScreen(animationsEnabled=animationsEnabled,onAllow={finishOnboarding(true)},onSkip={finishOnboarding(false)})
                "Downloads" -> {
                    Row(Modifier.fillMaxWidth().padding(top=16.dp,bottom=12.dp),verticalAlignment=Alignment.CenterVertically){Image(painterResource(R.drawable.logo_lockup),"ChonkyFetch",modifier=Modifier.height(44.dp).weight(1f),contentScale=ContentScale.Fit,alignment=Alignment.CenterStart);IconButton(onClick={screen="Settings"}){Icon(Icons.Default.Settings,"Settings",tint=Muted)}}
                    Row(Modifier.fillMaxWidth().background(card,RoundedCornerShape(18.dp)).clickable{openAdd(pasteLink)}.padding(start=12.dp,end=8.dp,top=8.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically){Image(painterResource(R.drawable.link_icon),"",modifier=Modifier.size(28.dp),contentScale=ContentScale.Fit);Spacer(Modifier.width(10.dp));Box(Modifier.weight(1f)){if(pasteLink.isBlank())Text("Paste a link, Chonku will fetch it",color=Muted,fontSize=14.sp);BasicTextField(value=pasteLink,onValueChange={pasteLink=it},singleLine=true,textStyle=MaterialTheme.typography.bodyMedium.copy(color=MaterialTheme.colorScheme.onSurface),modifier=Modifier.fillMaxWidth())};Spacer(Modifier.width(8.dp));Button(onClick={openAdd(pasteLink)},shape=RoundedCornerShape(14.dp),contentPadding=PaddingValues(horizontal=18.dp,vertical=10.dp)){Text("Fetch")}}
                    Spacer(Modifier.height(10.dp));Row(Modifier.fillMaxWidth().background(card,RoundedCornerShape(16.dp)).padding(horizontal=14.dp,vertical=11.dp),verticalAlignment=Alignment.CenterVertically){Icon(Icons.Default.Sync,"Background sync",tint=Green);Spacer(Modifier.width(10.dp));Text(if(items.any{it.status=="downloading"||it.status=="queued"})"Background sync active" else "Background sync ready",color=Muted,fontSize=13.sp)}
                    if(eventError.isNotBlank()){Spacer(Modifier.height(8.dp));Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer,RoundedCornerShape(14.dp)).padding(10.dp),verticalAlignment=Alignment.CenterVertically){Text(eventError,color=Red,fontSize=12.sp,modifier=Modifier.weight(1f));IconButton(onClick={ctx.getSharedPreferences("events",0).edit().remove("error").apply();eventError=""}){Icon(Icons.Default.Close,"Dismiss",tint=Red)}}}
                    val active=items.filter{it.status in setOf("downloading","queued","paused","interrupted","failed")};val completed=items.filter{it.status=="completed"}
                    if(items.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center){Column(horizontalAlignment=Alignment.CenterHorizontally){Image(painterResource(R.drawable.chonku_sleeping),"Chonku sleeping",modifier=Modifier.size(180.dp),contentScale=ContentScale.Fit);Spacer(Modifier.height(14.dp));Text("No downloads yet. Chonku is napping.",color=MaterialTheme.colorScheme.onSurface,fontSize=17.sp,fontWeight=FontWeight.Medium);Spacer(Modifier.height(16.dp));Button(onClick={openAdd("")},shape=RoundedCornerShape(16.dp)){Text("Fetch your first file")}}}
                    else LazyColumn(Modifier.weight(1f).fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(10.dp),contentPadding=PaddingValues(top=14.dp,bottom=18.dp)){
                        if(active.isNotEmpty()){item{SectionHeading("Active")};items(active,key={it.id}){d->DownloadCard(d,onOpen={selectedId=d.id;screen="Details"},onAction={a->service(a,d.id)})}}
                        if(completed.isNotEmpty()){item{SectionHeading("Completed")};items(completed,key={it.id}){d->DownloadCard(d,onOpen={selectedId=d.id;screen="Details"},onAction={a->service(a,d.id)})}}
                    }
                }
                "Settings" -> {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())){
                        Header("PREFERENCES","Settings",onBack={screen="Downloads"})
                        SettingCard{Row(verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f)){Text("Resumable downloads",fontWeight=FontWeight.SemiBold);Text("Keep completed chunks so a paused download can continue later.",color=Muted,fontSize=13.sp)};Switch(resumable,{resumable=it;prefs.edit().putBoolean("resumable",it).apply()})}}
                        Spacer(Modifier.height(12.dp));SettingCard{Text("Connections",fontWeight=FontWeight.SemiBold);Text("More connections can be faster. Some servers limit them.",color=Muted,fontSize=13.sp,modifier=Modifier.padding(top=3.dp));Row(Modifier.fillMaxWidth().padding(top=8.dp),horizontalArrangement=Arrangement.End,verticalAlignment=Alignment.CenterVertically){IconButton(onClick={workers=(workers-1).coerceAtLeast(1);prefs.edit().putInt("workers",workers).apply()}){Icon(Icons.Default.Remove,"Fewer connections",tint=Tangerine)};Text("$workers",color=MaterialTheme.colorScheme.onSurface,fontSize=22.sp,fontWeight=FontWeight.SemiBold);IconButton(onClick={workers=(workers+1).coerceAtMost(8);prefs.edit().putInt("workers",workers).apply()}){Icon(Icons.Default.Add,"More connections",tint=Tangerine)}}}
                        Spacer(Modifier.height(12.dp));SettingCard{Text("Theme",fontWeight=FontWeight.SemiBold);Row(Modifier.fillMaxWidth().padding(top=6.dp),horizontalArrangement=Arrangement.spacedBy(6.dp)){listOf("System","Light","Dark").forEach{choice->FilterChip(selected=themeChoice==choice,onClick={onThemeChoiceChange(choice)},label={Text(choice)})}}}
                        Spacer(Modifier.height(12.dp));SettingCard{Row(Modifier.fillMaxWidth().clickable{activity.openNotificationSettings()}.padding(vertical=3.dp),verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f)){Text("Notifications",fontWeight=FontWeight.SemiBold);Text(if(notificationsEnabled)"On" else "Off",color=Muted,fontSize=13.sp)};Icon(Icons.Default.Notifications,"Notification settings",tint=if(notificationsEnabled)Green else Muted)}}
                        Spacer(Modifier.height(12.dp));OutlinedButton(onClick={service("CLEAR");items=parseDownloads(ctx)},modifier=Modifier.fillMaxWidth()){Text("Clear completed and failed")}
                        Spacer(Modifier.height(8.dp));OutlinedButton(onClick={service("RESET");resumable=true;workers=4;onThemeChoiceChange("System")},modifier=Modifier.fillMaxWidth()){Text("Reset preferences")}
                        Spacer(Modifier.height(12.dp));SettingCard{Row(verticalAlignment=Alignment.CenterVertically){Image(painterResource(R.drawable.chonku_header),"ChonkyFetch",modifier=Modifier.size(64.dp),contentScale=ContentScale.Fit);Spacer(Modifier.width(12.dp));Column{Text("ChonkyFetch",fontSize=18.sp,fontWeight=FontWeight.Bold);Text("Big files. Chonky downloads.",color=Muted,fontSize=13.sp);Text("Version ${ctx.packageManager.getPackageInfo(ctx.packageName,0).versionName}",color=Muted,fontSize=12.sp)}}}
                        Spacer(Modifier.height(12.dp))
                    }
                }                "Details" -> {
                    if(selected==null)Text("Transfer is no longer available",color=Muted) else {
                        val publicationPrefs=ctx.getSharedPreferences("published",0)
                        val publishedUri=publicationPrefs.getString("uri_${selected.id}",null)?.let(Uri::parse)
                        DetailsScreen(selected,onBack={screen="Downloads"},onPauseResume={service(if(selected.status=="downloading")"PAUSE" else "RESUME",selected.id)},onCancel={service("CANCEL",selected.id)},onRetryPublication={service("RESUME",selected.id)},publishedUri=publishedUri,onOpen={uri->val type=ctx.contentResolver.getType(uri)?:"*/*";ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))},onShare={uri->val type=ctx.contentResolver.getType(uri)?:"*/*";ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"Share file"))})
                    }
                }
            }
        }
    }
    if(showAddSheet) ModalBottomSheet(onDismissRequest={showAddSheet=false;probeBusy=false;screen="Downloads"},sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),containerColor=MaterialTheme.colorScheme.surface){
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=20.dp).padding(bottom=24.dp)){
            Row(Modifier.fillMaxWidth().padding(top=4.dp,bottom=18.dp),verticalAlignment=Alignment.CenterVertically){Image(painterResource(R.drawable.paw_mark),"",modifier=Modifier.size(28.dp));Spacer(Modifier.width(10.dp));Text("Fetch a file",fontSize=22.sp,fontWeight=FontWeight.Bold,color=MaterialTheme.colorScheme.onSurface)}
            OutlinedTextField(value=url,onValueChange={url=it;hint="";nameNote="";probedMime="";probedServerName="";probeTypeLabel="";probeOk=false;probeBusy=false;probeSize=0L;probeRanges=false;unsupportedMessage="";invalidMessage=""},modifier=Modifier.fillMaxWidth(),placeholder={Text("Paste a direct file link",color=Muted)},singleLine=true,trailingIcon={Row{IconButton(onClick={val clip=ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager;url=clip.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty();hint="";probeOk=false;probeBusy=false;probedMime="";probedServerName="";probeTypeLabel="";nameNote="";unsupportedMessage="";invalidMessage=""}){Icon(Icons.Default.ContentPaste,"Paste link")};IconButton(onClick={url="";hint="";probeOk=false;probeBusy=false;probedMime="";probedServerName="";probeTypeLabel="";probeSize=0L;probeRanges=false;filename="";nameNote="";unsupportedMessage="";invalidMessage=""}){Icon(Icons.Default.Close,"Clear link")}}})
            Spacer(Modifier.height(6.dp));Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){TextButton(onClick={activity.lifecycleScope.launch{probeLink()}}){Text("Check link",color=Tangerine)}}
            if(probeBusy)Column(Modifier.fillMaxWidth().padding(vertical=6.dp),horizontalAlignment=Alignment.CenterHorizontally){Image(painterResource(R.drawable.chonku_sniffing),"Chonku sniffing a link",modifier=Modifier.size(120.dp),contentScale=ContentScale.Fit);Row(verticalAlignment=Alignment.CenterVertically){CircularProgressIndicator(modifier=Modifier.size(20.dp),color=Tangerine,strokeWidth=2.dp);Spacer(Modifier.width(8.dp));Text("Chonku is sniffing the link...",color=Muted,fontSize=13.sp)}}
            if(unsupportedMessage.isNotBlank()){Image(painterResource(R.drawable.chonku_headshake),"Chonku says this is not a direct file",modifier=Modifier.size(120.dp).align(Alignment.CenterHorizontally),contentScale=ContentScale.Fit);Text("That's a page, not a file",fontSize=18.sp,fontWeight=FontWeight.SemiBold,color=MaterialTheme.colorScheme.onSurface,modifier=Modifier.align(Alignment.CenterHorizontally));Text(unsupportedMessage,color=Muted,fontSize=13.sp,modifier=Modifier.padding(top=6.dp))}
            if(invalidMessage.isNotBlank()||hint.isNotBlank())Text(invalidMessage.ifBlank{hint},color=Red,fontSize=13.sp,modifier=Modifier.padding(vertical=8.dp))
            if(probeOk){
                SettingCard{Text("${probeTypeLabel}  ·  ${bytes(probeSize)}  ·  ${if(probeRanges)"Resumable" else "Single stream"}",color=MaterialTheme.colorScheme.onSurface,fontWeight=FontWeight.Medium)}
                Spacer(Modifier.height(12.dp));OutlinedTextField(value=filename,onValueChange={value->if(probedMime.isBlank()){filename=value}else{val decision=chooseDownloadName(value,probedServerName,"download",probedMime);filename=decision.name;nameNote=decision.warning.orEmpty()}},modifier=Modifier.fillMaxWidth(),label={Text("File name (extension locked to detected type)")},singleLine=true)
                if(nameNote.isNotBlank())Text(nameNote,color=Tangerine,fontSize=12.sp,modifier=Modifier.padding(top=5.dp))
                Text("Connections: ${prefs.getInt("workers",4)}",color=Muted,fontSize=13.sp,modifier=Modifier.padding(top=10.dp,bottom=12.dp))
            }
            Button(onClick={if(probeOk){val source=SourceAdapterRegistry.resolve(url);if(source is SourceDecision.DirectHttp){service("ADD",u=source.url,n=filename);showAddSheet=false;screen="Downloads";url="";filename="";pasteLink="";hint="";nameNote="";probedMime="";probedServerName="";probeTypeLabel="";probeOk=false;probeSize=0L;probeRanges=false;unsupportedMessage="";invalidMessage=""}}},enabled=probeOk&&!probeBusy,modifier=Modifier.fillMaxWidth().height(54.dp),shape=RoundedCornerShape(18.dp)){Text("Fetch it",fontWeight=FontWeight.SemiBold)}
        }
    }
}

@Composable private fun Header(eyebrow:String,title:String,onBack:()->Unit){Row(Modifier.fillMaxWidth().padding(top=20.dp,bottom=22.dp),verticalAlignment=Alignment.CenterVertically){IconButton(onClick=onBack){Icon(Icons.Default.ArrowBack,"Back",tint=Muted)};Column{Text(eyebrow,color=Tangerine,fontSize=10.sp);Text(title,color=MaterialTheme.colorScheme.onSurface,fontSize=23.sp,fontWeight=FontWeight.SemiBold)}}}
@Composable private fun OnboardingScreen(animationsEnabled:Boolean,onAllow:()->Unit,onSkip:()->Unit){
    val falling=remember{List(6){Animatable(0f)}}
    LaunchedEffect(animationsEnabled){if(animationsEnabled)falling.forEachIndexed{index,anim->launch{delay(index*160L);anim.animateTo(1f,tween(1250, easing=LinearEasing))}}}
    val transition=rememberInfiniteTransition(label="Chonku breathing")
    val breathing=if(animationsEnabled)transition.animateFloat(1f,1.02f,infiniteRepeatable(tween(1800),RepeatMode.Reverse),label="breathing").value else 1f
    val fallDistance=with(androidx.compose.ui.platform.LocalDensity.current){150.dp.toPx()}
    Box(Modifier.fillMaxSize().background(Cream)){
        Image(painterResource(R.drawable.paw_pattern),null,modifier=Modifier.fillMaxSize(),contentScale=ContentScale.Crop,alpha=0.045f)
        Column(Modifier.fillMaxSize().padding(horizontal=24.dp,vertical=20.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center){
            Box(Modifier.fillMaxWidth().height(250.dp),contentAlignment=Alignment.Center){
                Image(painterResource(R.drawable.chonku_happy),"Happy Chonku",modifier=Modifier.size(200.dp).graphicsLayer{scaleX=breathing;scaleY=breathing},contentScale=ContentScale.Fit)
                falling.forEachIndexed{index,progress->Image(painterResource(R.drawable.chunk_cube),"",modifier=Modifier.size(22.dp).align(Alignment.TopCenter).offset(x=((index-2)*38).dp).graphicsLayer{translationY=progress.value*fallDistance;alpha=if(progress.value>0.8f)(1f-progress.value)/0.2f else 1f},contentScale=ContentScale.Fit)}
            }
            Spacer(Modifier.height(14.dp));Text("Meet Chonku",fontSize=28.sp,fontWeight=FontWeight.Bold,color=Ink)
            Text("Paste a direct file link. Chonku fetches it in chunks, resumes if your net drops, and saves it to Downloads. No account, no tracking.",color=Muted,fontSize=15.sp,lineHeight=22.sp,modifier=Modifier.padding(top=9.dp,bottom=22.dp),textAlign=androidx.compose.ui.text.style.TextAlign.Center)
            Button(onClick=onAllow,modifier=Modifier.fillMaxWidth().height(54.dp),shape=RoundedCornerShape(18.dp)){Text("Allow notifications",fontWeight=FontWeight.SemiBold)}
            TextButton(onClick=onSkip){Text("Not now",color=Muted)}
        }
    }
}
@Composable private fun labelStyle()=MaterialTheme.typography.labelMedium.copy(letterSpacing=1.sp)
@Composable private fun SettingCard(content:@Composable ColumnScope.()->Unit){Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp)).border(1.dp,MaterialTheme.colorScheme.outlineVariant,RoundedCornerShape(14.dp)).padding(16.dp),content=content)}
private fun statusLabel(d:DownloadUi)=when{d.status=="completed"&&!d.published&&d.publicationError.isNotBlank()->"Failed";d.status=="completed"&&!d.published->"Done";d.error.contains("404")->"Failed";else->plainStatus(d.status)}
private fun statusColor(d:DownloadUi)=when{d.status=="completed"&&!d.published&&d.publicationError.isNotBlank()->Red;d.status=="completed"&&!d.published->Tangerine;d.status=="completed"->Green;d.status=="failed"->Red;d.status=="downloading"->Tangerine;else->Tangerine}
@Composable private fun SectionHeading(title:String){Text(title,color=Tangerine,fontWeight=FontWeight.SemiBold,fontSize=16.sp,modifier=Modifier.padding(start=3.dp,top=5.dp,bottom=1.dp))}
@Composable private fun DownloadCard(d:DownloadUi,onOpen:()->Unit,onAction:(String)->Unit){SettingCard{
    Text(d.name,color=MaterialTheme.colorScheme.onSurface,fontWeight=FontWeight.Bold,maxLines=1)
    if(d.status=="completed") Row(Modifier.fillMaxWidth().padding(top=5.dp),verticalAlignment=Alignment.CenterVertically){Text(bytes(d.downloaded),color=Muted,fontSize=13.sp);Spacer(Modifier.weight(1f));Text("Done",color=Green,fontWeight=FontWeight.SemiBold);TextButton(onClick=onOpen){Text("Details")}}
    else {
        Text(plainStatus(d.status),color=Muted,fontSize=13.sp,modifier=Modifier.padding(top=3.dp,bottom=9.dp))
        Box(Modifier.fillMaxWidth().height(12.dp).background(MaterialTheme.colorScheme.outlineVariant,RoundedCornerShape(50))){if(d.total>0)Box(Modifier.fillMaxWidth(d.progress).fillMaxHeight().background(Tangerine,RoundedCornerShape(50)))else if(d.status=="downloading")LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.Center),color=Tangerine,trackColor=MaterialTheme.colorScheme.outlineVariant)}
        val percent=if(d.total>0)"${(d.progress*100).toInt()}%" else "—";val stats=listOf(percent,d.sizeText).plus(if(d.speed>0)listOf("${bytes(d.speed.toLong())}/s") else emptyList()).plus(if(d.etaText.isNotBlank())listOf(d.etaText) else emptyList())
        Text(stats.joinToString("  ·  "),color=Muted,fontSize=12.sp,modifier=Modifier.padding(top=8.dp))
        Row(horizontalArrangement=Arrangement.spacedBy(4.dp),verticalAlignment=Alignment.CenterVertically){TextButton(onClick={onAction(if(d.status=="downloading")"PAUSE" else "RESUME")}){Text(if(d.status=="downloading")"Pause" else "Resume")};TextButton(onClick={onAction("CANCEL")}){Text("Cancel",color=Red)};Spacer(Modifier.weight(1f));TextButton(onClick=onOpen){Text("Details")}}
    }
} }

@Composable private fun DetailsScreen(d:DownloadUi,onBack:()->Unit,onPauseResume:()->Unit,onCancel:()->Unit,onRetryPublication:()->Unit,publishedUri:Uri?,onOpen:(Uri)->Unit,onShare:(Uri)->Unit){
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=18.dp)){
        Row(Modifier.fillMaxWidth().padding(top=8.dp,bottom=8.dp),verticalAlignment=Alignment.CenterVertically){IconButton(onClick=onBack){Icon(Icons.Default.ArrowBack,"Back",tint=Muted)};Text(d.name,color=MaterialTheme.colorScheme.onSurface,fontWeight=FontWeight.Bold,fontSize=20.sp,maxLines=1,modifier=Modifier.weight(1f))}
        when(d.status){
            "downloading"->{Image(painterResource(R.drawable.chonku_eating),"Chonku eating",modifier=Modifier.size(170.dp).align(Alignment.CenterHorizontally),contentScale=ContentScale.Fit);val belly=when{d.progress<0.25f->R.drawable.chonku_belly_1;d.progress<0.5f->R.drawable.chonku_belly_2;d.progress<=0.75f->R.drawable.chonku_belly_3;else->R.drawable.chonku_belly_4};Crossfade(targetState=belly,label="belly progress"){resource->Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center){Image(painterResource(resource),"Chonku progress",modifier=Modifier.size(120.dp),contentScale=ContentScale.Fit)}}}
            "paused"->{Image(painterResource(R.drawable.chonku_loaf),"Chonku loafing",modifier=Modifier.size(170.dp).align(Alignment.CenterHorizontally),contentScale=ContentScale.Fit);Text("Paused. Chonku is loafing.",color=Muted,fontSize=15.sp,modifier=Modifier.align(Alignment.CenterHorizontally))}
            "interrupted","failed"->{Image(painterResource(R.drawable.chonku_empty_bowl),"Chonku's empty bowl",modifier=Modifier.size(170.dp).align(Alignment.CenterHorizontally),contentScale=ContentScale.Fit);Text(d.error.ifBlank{plainStatus(d.status)},color=Red,fontSize=14.sp,modifier=Modifier.padding(vertical=8.dp));Button(onClick=onPauseResume,modifier=Modifier.fillMaxWidth().height(52.dp),shape=RoundedCornerShape(18.dp)){Text("Resume")}}
            "completed"->{Image(painterResource(R.drawable.chonku_happy),"Happy Chonku",modifier=Modifier.size(170.dp).align(Alignment.CenterHorizontally),contentScale=ContentScale.Fit);Text("Done. Full belly.",color=Green,fontSize=16.sp,fontWeight=FontWeight.SemiBold,modifier=Modifier.align(Alignment.CenterHorizontally))}
            "queued"->Image(painterResource(R.drawable.chonku_header),"Chonku ready",modifier=Modifier.size(170.dp).align(Alignment.CenterHorizontally),contentScale=ContentScale.Fit)
            else->Image(painterResource(R.drawable.chonku_header),"Chonku",modifier=Modifier.size(150.dp).align(Alignment.CenterHorizontally),contentScale=ContentScale.Fit)
        }
        Spacer(Modifier.height(12.dp))
        SettingCard{
            if(d.total>0)Text("${(d.progress*100).toInt()}%  ·  ${bytes(d.downloaded)} / ${bytes(d.total)}",color=MaterialTheme.colorScheme.onSurface,fontWeight=FontWeight.SemiBold)
            else Text("Bytes received so far: ${bytes(d.downloaded)}",color=MaterialTheme.colorScheme.onSurface,fontWeight=FontWeight.SemiBold)
            if(d.speed>0){Text("${bytes(d.speed.toLong())}/s",color=Muted,modifier=Modifier.padding(top=4.dp));if(d.etaText.isNotBlank())Text(d.etaText,color=Muted)}
        }
        if(d.total>0){Spacer(Modifier.height(14.dp));Text("Chunks",color=Tangerine,fontSize=16.sp,fontWeight=FontWeight.SemiBold);if(d.chunks.isEmpty())Text("No chunks yet",color=Muted,fontSize=13.sp) else d.chunks.chunked(3).forEachIndexed{rowIndex,row->Row(Modifier.fillMaxWidth().padding(top=8.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)){row.forEachIndexed{columnIndex,chunk->val index=rowIndex*3+columnIndex;val span=(chunk.end-chunk.start).coerceAtLeast(1);val progress=((chunk.current-chunk.start).toFloat()/span).coerceIn(0f,1f);Box(Modifier.weight(1f).height(42.dp).background(MaterialTheme.colorScheme.outlineVariant,RoundedCornerShape(12.dp))){if(progress>0f)Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(Tangerine,RoundedCornerShape(12.dp)));Text(if(progress>=1f)"✓" else "${index+1}",color=if(progress>=1f)Color.White else MaterialTheme.colorScheme.onSurface,fontWeight=FontWeight.Bold,modifier=Modifier.align(Alignment.Center))}};repeat(3-row.size){Spacer(Modifier.weight(1f))}}}}
        if(d.status=="completed"){
            if(d.publicationError.isNotBlank()){Text(d.publicationError,color=Red,fontSize=13.sp,modifier=Modifier.padding(top=10.dp));TextButton(onClick=onRetryPublication){Text("Retry publication",color=Tangerine)}}
            if(publishedUri!=null)Row(Modifier.fillMaxWidth().padding(top=10.dp),horizontalArrangement=Arrangement.spacedBy(10.dp)){Button(onClick={onOpen(publishedUri)},modifier=Modifier.weight(1f)){Text("Open")};OutlinedButton(onClick={onShare(publishedUri)},modifier=Modifier.weight(1f)){Text("Share")}}
            else Text(if(d.published)"Published file location is unavailable." else "File is still being published.",color=Muted,fontSize=13.sp,modifier=Modifier.padding(top=10.dp))
        }else if(d.status!="cancelled"&&d.status!="failed"&&d.status!="interrupted"){
            Row(Modifier.fillMaxWidth().padding(top=10.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)){OutlinedButton(onClick=onPauseResume,modifier=Modifier.weight(1f)){Text(if(d.status=="downloading")"Pause" else "Resume")};OutlinedButton(onClick=onCancel,modifier=Modifier.weight(1f)){Text("Cancel",color=Red)}}
        }else if(d.status=="failed"||d.status=="interrupted")OutlinedButton(onClick=onCancel,modifier=Modifier.fillMaxWidth().padding(top=8.dp)){Text("Cancel",color=Red)}
        Spacer(Modifier.height(20.dp))
    }
}
