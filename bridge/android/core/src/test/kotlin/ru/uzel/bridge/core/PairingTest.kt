package ru.uzel.bridge.core

import org.junit.Test
import org.junit.Assert.*

class PairingTest {
    private val pin="a".repeat(64)
    private fun qr(ip:String)="UZEL1|"+ip+"|18771|"+pin+"|"+"0".repeat(48)

    @Test fun explicitComputerOrLocalInvite() {
        for (base in listOf("http://127.0.0.1:19889", "https://my-pc.test", "http://192.168.1.15:8770/",
            "https://my-pc.test/uzel", "https://[::1]:8770", Pairing.parse(qr("10.2.3.4"))!!.base)) {
            assertTrue(base, Pairing.validBase(base))
        }
    }

    @Test fun noDefaultOrEmbeddedPasswords() {
        for (base in listOf("", " ", "192.168.1.1", "http://", "ftp://my-pc", "http:///broken",
            "http://admin:p@host", "https://some.host/#foo", "http://computer?token=key",
            "http://host:98765", "https://host:0", "http://a b", "https://host:18771", "http://10.2.3.4:18771/~"+pin,
            "https://10.2.3.4:18771/~other", "https://example.test:18771/~"+pin, "https://a/../b", "https://a//b")) {
            assertFalse(base, Pairing.validBase(base))
        }
    }

    @Test fun homeOnly() {
        for (ip in listOf("127.0.0.1","8.8.8.8","172.32.0.1","192.168.3.257","host","192.168.2.2/a","10.0.0.1@other")) {
            assertNull(Pairing.parse(qr(ip)))
        }
        val parsed=Pairing.parse(qr("192.168.1.20"))!!
        assertEquals("https://192.168.1.20:18771/~"+pin,parsed.base)
        assertNull(Pairing.parse(qr("10.0.0.7")+"oops"))
        assertNull(Pairing.parse(qr("10.0.0.7").replace("18771","80")))
        assertNull(Pairing.parse(qr("10.0.0.7").replace(pin,"")))
    }

    @Test fun rejectUnpinnedAndRedirects() {
        assertTrue(runCatching{Pairing.open("https://10.1.1.2:18771/health")}.isFailure)
        assertTrue(runCatching{Pairing.open("http://10.1.1.2:18771/~"+pin+"/health")}.isFailure)
        val c=Pairing.open(Pairing.parse(qr("192.168.0.1"))!!.base+"/health")
        assertFalse(c.instanceFollowRedirects)
        assertEquals("/health",c.url.path)
        c.disconnect()
    }
}
