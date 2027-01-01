package ru.uzel.bridge.core

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.HttpURLConnection
import com.google.crypto.tink.subtle.Ed25519Verify
import java.security.MessageDigest
import java.util.Base64

// Ключ контрольного канала. Закрытая часть остаётся у издателя.
private const val PUBLIC_KEY="dQu81EPPilSXO4gNHeri3/oy3WdUkRNVkHTeFG4hpvo="

class AppRelease private constructor(val version:Int, val file:String, val size:Long, val sha256:String) {
    fun newer(installed:Int)=version>installed

    companion object {
        fun decode(body:String):AppRelease {
            require(body.length<=16384)
            val j=JSONObject(body)
            require(j.length()==8 && j.getString("product")=="UZEL" && j.getString("channel")=="pilot" &&
                    j.getString("platform")=="android")
            val file=j.getString("file")
            val size=j.getLong("size")
            val version=j.getInt("version")
            val hash=j.getString("sha256")
            require(j.get("version") is Int && (j.get("size") is Int || j.get("size") is Long))
            require(version>0 && size in 1L..(256L*1024*1024))
            require(Regex("[A-Za-zА-Яа-яЁё0-9_ .()—-]{1,150}\\.apk").matches(file) && !file.contains(".."))
            require(Regex("[0-9a-f]{64}").matches(hash))
            val canonical="""{"channel":"pilot","file":"$file","platform":"android","product":"UZEL","sha256":"$hash","size":$size,"version":$version}"""
            // Это исходная 32-байтная открытая часть без префикса Tink.
            // Проверка выбрасывает исключение при неверной подписи.
            val decoder = Base64.getDecoder()
            val verifier = Ed25519Verify(decoder.decode(PUBLIC_KEY))
            verifier.verify(decoder.decode(j.getString("signature")), canonical.toByteArray(Charsets.UTF_8))
            return AppRelease(version,file,size,hash)
        }
    }
}

class UpdateSource private constructor(val manifest:String,private val code:String?) {
    companion object {
        fun read(input:String):UpdateSource {
            val value=input.trim()
            if (value.startsWith("UZELUP1|")) {
                val parts=value.split('|')
                require(parts.size==5 && parts[2]=="18772")
                val peer=Pairing.parse("UZEL1|"+parts[1]+"|18771|"+parts[3]+"|"+parts[4])
                require(peer!=null)
                return UpdateSource("https://"+peer.address+":18772/~"+parts[3]+"/android.json",parts[4])
            }
            require(value.length<=600 && Regex("https://[a-zA-Z0-9.-]+(?::443)?/(?:[A-Za-z0-9_-]+/)*android\\.json").matches(value))
            val uri=URI(value)
            require(uri.host!=null && uri.userInfo==null)
            return UpdateSource(value,null)
        }
    }
    fun apk(info:AppRelease):String {
        val name=if (code!=null) "android.apk" else URI(null,null,info.file,null).toASCIIString()
        return manifest.substringBeforeLast('/')+"/"+name
    }

    private fun <T> receive(url:String,max:Long, use:(InputStream)->T):T {
        val request:HttpURLConnection=Pairing.updateConnection(url)
        try {
            request.connectTimeout=8000
            request.readTimeout=30000
            request.instanceFollowRedirects=false
            request.useCaches=false
            request.setRequestProperty("Accept-Encoding","identity")
            code?.let { request.setRequestProperty("X-Uzel-Update",it) }
            require(request.responseCode==200 && request.contentLengthLong<=max)
            require(request.contentEncoding==null || request.contentEncoding.equals("identity",true))
            return request.inputStream.use(use)
        } finally { request.disconnect() }
    }

    fun check():AppRelease=receive(manifest,16384L) { input ->
        val out=ByteArrayOutputStream()
        val buf=ByteArray(4096)
        while(true){
            val n=input.read(buf)
            if(n<0)break
            require(out.size()+n<=16384)
            out.write(buf,0,n)
        }
        AppRelease.decode(out.toString("UTF-8"))
    }

    fun download(info:AppRelease,out:OutputStream)=receive(apk(info),info.size) {
        checkedCopy(it,out,info.size,info.sha256)
    }
}

internal fun checkedCopy(input:InputStream,out:OutputStream,size:Long,expected:String) {
    val digest=MessageDigest.getInstance("SHA-256")
    val buf=ByteArray(65536)
    var total=0L
    while(true) {
        val n=input.read(buf)
        if(n<0)break
        total+=n
        require(total<=size)
        digest.update(buf,0,n)
        out.write(buf,0,n)
    }
    val actual=digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    require(total==size && actual==expected)
}
