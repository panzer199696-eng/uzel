package ru.uzel.bridge.core

import java.net.HttpURLConnection
import java.net.URL
import java.net.Proxy
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.cert.CertificateException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Закреплённый сертификат из QR. Правила применяются только к данному соединению. */
object Pairing {
    private val hash=Regex("[0-9a-f]{64}")
    class Invite(val address:String,val base:String,private val code:String) {
        fun redeem():String {
            val conn=open(base+"/pair")
            return try {
                conn.connectTimeout=6000
                conn.readTimeout=8000
                conn.requestMethod="POST"
                conn.setRequestProperty("X-Uzel-Code",code)
                conn.doOutput=true
                conn.setFixedLengthStreamingMode(0)
                conn.outputStream.close()
                require(conn.responseCode==200)
                val data=conn.inputStream.bufferedReader().use { it.readText() }.trim()
                require(hash.matches(data))
                data
            } finally {conn.disconnect()}
        }
    }

    private fun lan(address:String):Boolean {
        val x=address.split('.')
        if (x.size!=4 || x.any { it.toIntOrNull() !in 0..255 || it.toInt().toString()!=it })return false
        return x[0]=="10" || (x[0]=="172" && x[1].toInt() in 16..31) ||
            (x[0]=="192" && x[1]=="168")
    }

    /** Ничего не подставляем за пользователя. Секреты и параметры не должны попасть в адрес ПК. */
    fun validBase(value: String): Boolean {
        val uri = runCatching { java.net.URI(value.trim()) }.getOrNull() ?: return false
        if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() ||
            uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            uri.rawAuthority.endsWith(":") || (uri.port != -1 && uri.port !in 1..65535)) return false
        val path = uri.rawPath.orEmpty()
        if (uri.port == 18771 || path.startsWith("/~")) {
            return uri.scheme == "https" && uri.port == 18771 && lan(uri.host) &&
                path.startsWith("/~") && hash.matches(path.removePrefix("/~").removeSuffix("/"))
        }
        // Допускается обычный подкаталог обратного прокси.
        return "//" !in path && path.split('/').all { it != "." && it != ".." && it.matches(Regex("[a-zA-Z0-9._~-]*")) }
    }

    fun parse(qr:String):Invite? {
        val x=qr.split('|')
        if (x.size!=5 || x[0]!="UZEL1" || !lan(x[1]) || x[2]!="18771" ||
            !hash.matches(x[3]) || !Regex("[0-9a-f]{48}").matches(x[4]))return null
        return Invite(x[1],"https://"+x[1]+":18771/~"+x[3],x[4])
    }

    fun open(value:String):HttpURLConnection = openPinned(value,18771)
    internal fun updateConnection(value:String):HttpURLConnection = openPinned(value,18772)
    private fun openPinned(value:String, port:Int):HttpURLConnection {
        val original=URL(value)
        if(original.port!=port && !original.path.startsWith("/~")) {
            return (original.openConnection() as HttpURLConnection).apply {instanceFollowRedirects=false}
        }
        require(original.protocol=="https" && original.port==port && lan(original.host) &&
            original.userInfo==null && original.path.startsWith("/~"))
        val pin=original.path.removePrefix("/~").substringBefore('/')
        require(hash.matches(pin))
        val tail=original.file.removePrefix("/~"+pin)
        require(tail.startsWith("/") && !tail.startsWith("//"))
        val url=URL("https",original.host,port,tail)
        val expected=pin.chunked(2).map {it.toInt(16).toByte()}.toByteArray()
        val trust=object:X509TrustManager {
            override fun getAcceptedIssuers()=emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain:Array<X509Certificate>,authType:String) {
                throw CertificateException("Неверное назначение")
            }
            override fun checkServerTrusted(chain:Array<X509Certificate>,authType:String) {
                val cert=chain.firstOrNull() ?: throw CertificateException("Нет сертификата")
                cert.checkValidity()
                if(!MessageDigest.isEqual(expected,MessageDigest.getInstance("SHA-256").digest(cert.encoded))) {
                    throw CertificateException("ПК не совпадает с QR")
                }
            }
        }
        val ctx=SSLContext.getInstance("TLS")
        ctx.init(null,arrayOf(trust),null)
        return (url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection).apply {
            instanceFollowRedirects=false
            useCaches=false
            sslSocketFactory=ctx.socketFactory
            setHostnameVerifier {host,session->
                host==original.host && runCatching {
                    MessageDigest.isEqual(expected,MessageDigest.getInstance("SHA-256").digest(session.peerCertificates[0].encoded))
                }.getOrDefault(false)
            }
        }
    }
}
