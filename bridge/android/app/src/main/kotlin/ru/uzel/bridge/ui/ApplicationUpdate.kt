package ru.uzel.bridge.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.uzel.bridge.BuildConfig
import ru.uzel.bridge.R
import ru.uzel.bridge.core.AppRelease
import ru.uzel.bridge.core.UpdateSource
import java.io.File
import java.security.MessageDigest

@Suppress("DEPRECATION") // На Android 8 используются системные поля signatures и versionCode.
private fun verifiedFile(ctx:Context, file:File, info:AppRelease):Boolean {
    if (!info.newer(BuildConfig.VERSION_CODE) || !file.isFile || file.length()!=info.size) return false
    val digest=MessageDigest.getInstance("SHA-256")
    file.inputStream().use { src ->
        val block=ByteArray(65536)
        while(true){
            val n=src.read(block)
            if(n<0)break
            digest.update(block,0,n)
        }
    }
    if(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }!=info.sha256)return false
    val pm=ctx.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES
    val installed = pm.getPackageInfo(ctx.packageName, flags)
    val update = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
    if (update.packageName != ctx.packageName) return false
    if (Build.VERSION.SDK_INT >= 28) {
        val mine = installed.signingInfo?.apkContentsSigners?.toSet() ?: return false
        return update.longVersionCode == info.version.toLong() &&
            update.longVersionCode > installed.longVersionCode && mine.isNotEmpty() &&
            mine == update.signingInfo?.apkContentsSigners?.toSet()
    }
    val mine = installed.signatures?.toSet() ?: return false
    return update.versionCode == info.version && update.versionCode > installed.versionCode &&
        mine.isNotEmpty() && mine == update.signatures?.toSet()
}

@Composable
internal fun ApplicationUpdate(openIntent:(Intent)->Unit, inUse: Boolean) {
    val ctx=LocalContext.current
    val labels=LocalResources.current
    val scope=rememberCoroutineScope()
    val prefs=remember {ctx.getSharedPreferences("release_channel",Context.MODE_PRIVATE)}
    var address by remember { mutableStateOf(prefs.getString("url","")?:"") }
    var result by remember { mutableStateOf("") }
    var offer by remember { mutableStateOf<Pair<UpdateSource,AppRelease>?>(null) }
    var ready by remember { mutableStateOf<File?>(null) }
    var busy by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(address.isNotEmpty()) }
    val error=stringResource(R.string.release_error)
    fun requestOffer(input:String) {
        if(busy)return
        busy=true
        offer=null
        ready=null
        result=labels.getString(R.string.checking)
        scope.launch {
            try {
                val pair=withContext(Dispatchers.IO){
                    val source=UpdateSource.read(input)
                    source to source.check()
                }
                if(input.trim().startsWith("https://"))prefs.edit().putString("url",input.trim()).apply()
                if(pair.second.newer(BuildConfig.VERSION_CODE)){
                    offer=pair
                    result=labels.getString(R.string.release_offer,pair.second.version,(pair.second.size+1048575)/1048576)
                } else result=labels.getString(R.string.release_latest,BuildConfig.VERSION_NAME)
            } catch(_:Exception){result=error} finally {busy=false}
        }
    }
    val scan = qrAction(
        stringResource(R.string.release_scan),
        denied = { result = labels.getString(R.string.qr_permission) },
    ) { raw ->
        if (raw.startsWith("UZELUP1|")) requestOffer(raw) else result = error
    }
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.release_info, BuildConfig.VERSION_NAME))
        if (inUse) {
            Text(stringResource(R.string.release_wait))
            return@Column
        }
        FilledTonalButton(onClick = scan, enabled = !busy) {
            Text(stringResource(R.string.release_scan))
        }
        TextButton(onClick = { manual = !manual }, enabled = !busy) {
            Text(stringResource(if (manual) R.string.hide_options else R.string.release_manual))
        }
        if (manual) {
            OutlinedTextField(value=address,onValueChange={
                address=it.take(600);offer=null;ready=null;result=""
            },enabled=!busy,singleLine=true,modifier=Modifier.fillMaxWidth(),
                label={Text(stringResource(R.string.release_channel))},
                placeholder={Text("https://…/android.json")})
            FilledTonalButton(onClick={requestOffer(address)},enabled=!busy && address.trim().startsWith("https://")) {
                Text(stringResource(R.string.release_check))
            }
        }
        if(result.isNotEmpty())Text(result)
        val pair=offer
        if(pair!=null) {
            val file=ready
            if(file==null) {
                Button(enabled=!busy,onClick={
                    busy=true
                    result=labels.getString(R.string.release_downloading)
                    scope.launch {
                        try {
                            ready=withContext(Dispatchers.IO){
                                val folder=File(ctx.cacheDir,"app-release")
                                check(folder.isDirectory || folder.mkdirs())
                                val target=File(folder,"update-${pair.second.version}.apk")
                                val tmp=File.createTempFile("part-",".apk",folder)
                                try{
                                    tmp.outputStream().use { pair.first.download(pair.second,it) }
                                    check(verifiedFile(ctx,tmp,pair.second))
                                    check(tmp.renameTo(target))
                                    target
                                } finally {tmp.delete()}
                            }
                            result=labels.getString(R.string.release_ready)
                        } catch(_:Exception){result=error} finally {busy=false}
                    }
                }) {Text(stringResource(R.string.release_download))}
            } else {
                Button(enabled=!busy,onClick={
                    if(!ctx.packageManager.canRequestPackageInstalls()){
                        result=labels.getString(R.string.release_permission)
                        openIntent(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+ctx.packageName)))
                    } else {
                        busy=true
                        scope.launch {
                            try{
                                check(withContext(Dispatchers.IO){verifiedFile(ctx,file,pair.second)})
                                val uri=FileProvider.getUriForFile(ctx,ctx.packageName+".updates",file)
                                openIntent(Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                            } catch(_:Exception){result=error} finally {busy=false}
                        }
                    }
                }) { Text(stringResource(R.string.release_install)) }
            }
        }
    }
}
