package ru.uzel.bridge.core

/** Чем кончился прошлый процесс приложения — по-человечески. */
enum class ExitKind { FORCED, CRASH, LOW_MEMORY, UPDATE, NORMAL, OTHER }

/**
 * Причина последней остановки процесса (`ApplicationExitInfo`, Android 11+;
 * ТЗ 16.11.2026, пакет Т, пункт 8). 16.11.2026 выяснилось, что ColorOS
 * остановила мост («highpower … not in recent») и четыре дня этого никто не
 * заметил. Здесь только диагноз: причину на устройстве исследуют отдельно,
 * код её наугад не «лечит».
 */
object ExitDiagnosis {
    // Значения констант ApplicationExitInfo.REASON_* — без android.* в :core.
    const val REASON_UNKNOWN = 0
    const val REASON_EXIT_SELF = 1
    const val REASON_SIGNALED = 2
    const val REASON_LOW_MEMORY = 3
    const val REASON_CRASH = 4
    const val REASON_CRASH_NATIVE = 5
    const val REASON_ANR = 6
    const val REASON_INITIALIZATION_FAILURE = 7
    const val REASON_PERMISSION_CHANGE = 8
    const val REASON_EXCESSIVE_RESOURCE_USAGE = 9
    const val REASON_USER_REQUESTED = 10
    const val REASON_USER_STOPPED = 11
    const val REASON_DEPENDENCY_DIED = 12
    const val REASON_OTHER = 13
    const val REASON_FREEZER = 14
    const val REASON_PACKAGE_STATE_CHANGE = 15
    const val REASON_PACKAGE_UPDATED = 16

    /**
     * Принудительной считаем остановку «сверху»: force-stop (USER_REQUESTED —
     * так система записывает и остановку диспетчером питания прошивки), сигнал,
     * перерасход ресурсов, «прочее» системы. Нажатие человеком «Остановить» в
     * настройках выглядит так же — поэтому на экран идёт и текст причины.
     */
    fun classify(reason: Int, description: String?): ExitKind {
        if (description?.contains("highpower", ignoreCase = true) == true) return ExitKind.FORCED
        return when (reason) {
            REASON_USER_REQUESTED, REASON_SIGNALED, REASON_EXCESSIVE_RESOURCE_USAGE, REASON_OTHER -> ExitKind.FORCED
            REASON_CRASH, REASON_CRASH_NATIVE, REASON_ANR, REASON_INITIALIZATION_FAILURE -> ExitKind.CRASH
            REASON_LOW_MEMORY -> ExitKind.LOW_MEMORY
            REASON_PACKAGE_UPDATED, REASON_PACKAGE_STATE_CHANGE -> ExitKind.UPDATE
            REASON_EXIT_SELF -> ExitKind.NORMAL
            else -> ExitKind.OTHER
        }
    }

    /** Красная карточка: принудительная остановка, ещё не виденная, при включённом мосте. */
    fun alert(kind: ExitKind, atMs: Long, ackedAtMs: Long, bridgeWanted: Boolean, sinceMs: Long = 0L): Boolean =
        kind == ExitKind.FORCED && bridgeWanted && atMs > ackedAtMs && atMs > sinceMs
}
