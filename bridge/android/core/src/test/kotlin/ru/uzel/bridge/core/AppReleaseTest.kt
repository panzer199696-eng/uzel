package ru.uzel.bridge.core

import org.junit.Test
import org.junit.Assert.*
import java.io.ByteArrayOutputStream

class AppReleaseTest {
    private val signed = """{"product":"UZEL","channel":"pilot","version":12,"platform":"android",
        "file":"УЗЕЛ — Android 1.5.0 пилот.apk","size":20735327,
        "sha256":"91a02728516e33f01a96a3d02c66f7a19c53592a185a01cd6d04fefb2ffcefbe",
        "signature":"IXh5hSzCNE8wsOO2crqWrArmTERYBnqjPIKMdcI3cL7RhX1kZ32P1CAP+aBu3qsy1p87OujME9zubYgRkhq8BQ=="}"""
    @Test fun genuine() {
        val info=AppRelease.decode(signed)
        assertTrue(info.newer(11))
        assertFalse(info.newer(12))
        assertFalse(info.newer(13))
        assertEquals(20735327L,info.size)
    }
    @Test fun forged() {
        for (bad in listOf(signed.replace(":12",":13"),signed.replace("android","windows"),
            signed.replace("УЗЕЛ","../УЗЕЛ"),signed.replace("20735327","20735328"),
            signed.replace("IXh5","XXh5"),signed.replace("91a0","92a0"))) {
            assertTrue(runCatching { AppRelease.decode(bad) }.isFailure)
        }
    }
    @Test fun rejectsIncompleteSignatureAndRollback() {
        val noSignature = signed.replace(Regex(""""signature":"[^"]+""""), """"signature":""""")
        assertTrue(runCatching { AppRelease.decode(noSignature) }.isFailure)
        val info = AppRelease.decode(signed)
        assertFalse(info.newer(Int.MAX_VALUE))
    }
    @Test fun addresses() {
        for (url in listOf("http://updates.example.org/android.json","file:///tmp/android.json",
            "https://example.org/a/../android.json","https://u@host/android.json",
            "https://host/android.json?k=x","https://host:9999/android.json")) {
            assertTrue(runCatching { UpdateSource.read(url) }.isFailure)
        }
        val link=UpdateSource.read("https://example.org/pilot/android.json")
        assertTrue(link.apk(AppRelease.decode(signed)).startsWith("https://example.org/pilot/%D0"))
        val local="UZELUP1|192.168.1.5|18772|"+"a".repeat(64)+"|"+"b".repeat(48)
        assertTrue(UpdateSource.read(local).manifest.endsWith("/android.json"))
        for (bad in listOf(local.replace("192.168.1.5","8.8.8.8"),local.replace("18772","18771"),
                           local.dropLast(1),local.replace("UZELUP1","UZEL1"))) {
            assertTrue(runCatching { UpdateSource.read(bad) }.isFailure)
        }
    }
    @Test fun bytes() {
        val digest="ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        for (input in listOf("ab","abcd","abb","abc")) {
            val result=runCatching { checkedCopy(input.byteInputStream(),ByteArrayOutputStream(),3L,digest) }
            assertEquals(input=="abc",result.isSuccess)
        }
    }
}
