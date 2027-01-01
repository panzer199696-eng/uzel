package ru.uzel.bridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Пакет Т, пункт 8: причина последней остановки процесса (`ApplicationExitInfo`). */
class ExitDiagnosisTest {

    @Test
    fun `остановка до ручного включения не прерывала запись`() {
        val old = ExitDiagnosis.classify(ExitDiagnosis.REASON_OTHER, "[KILL UID] REQUEST_INSTALL_PACKAGES changed")
        assertFalse(ExitDiagnosis.alert(old, 150, 100, true, sinceMs = 200))
        assertFalse(ExitDiagnosis.alert(ExitKind.FORCED, 200, 100, true, sinceMs = 200))
    }

    @Test
    fun `сторож сохраняет предупреждение о реальном прерывании`() {
        assertTrue(ExitDiagnosis.alert(ExitKind.FORCED, 210, 100, true, sinceMs = 200))
        assertFalse(ExitDiagnosis.alert(ExitKind.FORCED, 210, 210, true, sinceMs = 200))
        assertFalse(ExitDiagnosis.alert(ExitKind.FORCED, 210, 100, false, sinceMs = 200))
    }

    @Test
    fun `принудительные остановки`() {
        // Описание — как могла бы написать ColorOS; само поведение исследуется на устройстве.
        assertEquals(ExitKind.FORCED, ExitDiagnosis.classify(ExitDiagnosis.REASON_USER_REQUESTED, "stop ru.uzel.bridge due to highpower: not in recent"))
        assertEquals(ExitKind.FORCED, ExitDiagnosis.classify(ExitDiagnosis.REASON_OTHER, null))
        assertEquals(ExitKind.FORCED, ExitDiagnosis.classify(ExitDiagnosis.REASON_EXCESSIVE_RESOURCE_USAGE, null))
        assertEquals(ExitKind.FORCED, ExitDiagnosis.classify(ExitDiagnosis.REASON_SIGNALED, null))
        assertEquals("неизвестная причина, но в тексте highpower", ExitKind.FORCED, ExitDiagnosis.classify(0, "kill: HighPower app"))
    }

    @Test
    fun `обычные выходы — без тревоги`() {
        assertEquals(ExitKind.UPDATE, ExitDiagnosis.classify(ExitDiagnosis.REASON_PACKAGE_UPDATED, null))
        assertEquals(ExitKind.NORMAL, ExitDiagnosis.classify(ExitDiagnosis.REASON_EXIT_SELF, null))
        assertEquals(ExitKind.CRASH, ExitDiagnosis.classify(ExitDiagnosis.REASON_CRASH, null))
        assertEquals(ExitKind.CRASH, ExitDiagnosis.classify(ExitDiagnosis.REASON_ANR, null))
        assertEquals(ExitKind.LOW_MEMORY, ExitDiagnosis.classify(ExitDiagnosis.REASON_LOW_MEMORY, null))
        assertEquals(ExitKind.OTHER, ExitDiagnosis.classify(0, null))
    }

    @Test
    fun `красная карточка — только принудительная, свежая и при включённом мосте`() {
        assertTrue(ExitDiagnosis.alert(ExitKind.FORCED, atMs = 200, ackedAtMs = 100, bridgeWanted = true))
        assertFalse("уже видели", ExitDiagnosis.alert(ExitKind.FORCED, atMs = 100, ackedAtMs = 100, bridgeWanted = true))
        assertFalse("мост выключен — нечего тревожиться", ExitDiagnosis.alert(ExitKind.FORCED, 200, 100, bridgeWanted = false))
        assertFalse(ExitDiagnosis.alert(ExitKind.UPDATE, 200, 100, true))
        assertFalse(ExitDiagnosis.alert(ExitKind.CRASH, 200, 100, true))
    }
}
