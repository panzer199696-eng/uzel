package ru.uzel.bridge.core

import java.io.File
import java.util.TreeMap
import java.util.Locale

/** Метаданные фрагмента в спуле. */
data class SpoolMeta(
    /** Время по часам телефона в момент накопления фрагмента. */
    val deviceTimeMs: Long? = null,
)

/** Отложенный фрагмент: тело в `.opus`, метаданные в `.json` рядом. */
class SpooledChunk(
    /** Файл с телом запроса в формате `opus-frames/1`. */
    val path: File,
    /** Астрономическое время накопления в наносекундах. */
    val spooledNs: Long,
    /** Порядковый номер внутри спула. */
    val seq: Int,
    val nBytes: Int,
    val deviceTimeMs: Long?,
) {
    fun read(): ByteArray = path.readBytes()
}

/**
 * Очередь неотправленного на диске — аналог `bridge/uzel_bridge/spool.py`.
 *
 * Телефон без связи сутками не должен забивать память насмерть: при
 * превышении `maxBytes` удаляются самые старые фрагменты, счётчик
 * удалений копится в [droppedOld].
 */
class DiskSpool(
    rootDir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    val root: File = rootDir.apply { mkdirs() }

    // Досылка с экрана и службой делит один индекс. Сетевой запрос не блокирует add().
    internal val deliveryLock = Any()

    /** Сколько старых фрагментов удалено из-за лимита размера. */
    var droppedOld: Int = 0
        private set

    // Обход каталога нужен только после запуска процесса. Основной поток берёт
    // последнее известное число фрагментов без блокировки на дисковом вводе.
    @Volatile var cachedCount: Int = 0
        private set
    private var ready = false
    private var byteCount = 0L
    private var seq = 0
    private val sizes = TreeMap<String, Int>()

    private fun restore() {
        if (ready) return
        val names = root.list()?.toHashSet() ?: throw java.io.IOException("Недоступен каталог очереди")
        for (name in names) {
            if (!name.endsWith(".json")) continue
            val base = name.removeSuffix(".json")
            if (!CHUNK_NAME.matches(base) || "$base.opus" !in names) continue
            val bytes = File(root, "$base.opus").length()
            if (bytes <= 0L || bytes > Int.MAX_VALUE) continue
            sizes[base] = bytes.toInt()
            byteCount += bytes
            seq = maxOf(seq, parseName(name).second + 1)
        }
        cachedCount = sizes.size
        ready = true
    }

    private fun forget(base: String) {
        byteCount -= sizes.remove(base) ?: return
        cachedCount = sizes.size
    }

    companion object {
        private val CHUNK_NAME = Regex("[0-9]{19}_[0-9]{6,10}")
        const val DEFAULT_MAX_BYTES: Long = 256L * 1024 * 1024

        /** Числа в наших метаданных — только эти ключи, все целые. */
        private val DEVICE_TIME = Regex("\"device_time_ms\"\\s*:\\s*(-?\\d+)")
    }

    /** Кладёт фрагмент в спул атомарной записью пары файлов. */
    @Synchronized
    fun add(payload: ByteArray, meta: SpoolMeta = SpoolMeta()): SpooledChunk {
        require(payload.isNotEmpty()) { "пустой фрагмент" }
        restore()
        val ns = System.currentTimeMillis() * 1_000_000L
        val mySeq = seq++
        // Оба поля с фиксированной шириной: лексикографический порядок
        // имён совпадает с хронологическим.
        val base = String.format(Locale.ROOT, "%019d_%06d", ns, mySeq)
        val opus = File(root, "$base.opus")
        val json = File(root, "$base.json")

        atomicWrite(opus, payload)
        val jsonText = buildString {
            append("{\"spooled_ns\":").append(ns)
            append(",\"seq\":").append(mySeq)
            append(",\"n_bytes\":").append(payload.size)
            append(",\"device_time_ms\":").append(meta.deviceTimeMs ?: "null")
            append("}")
        }
        atomicWrite(json, jsonText.toByteArray(Charsets.UTF_8))

        sizes[base] = payload.size
        byteCount += payload.size
        cachedCount = sizes.size
        val chunk = SpooledChunk(opus, ns, mySeq, payload.size, meta.deviceTimeMs)
        enforceLimit()
        return chunk
    }

    /** Неотправленные фрагменты по возрастанию времени накопления. */
    @Synchronized
    fun pending(limit: Int = Int.MAX_VALUE): List<SpooledChunk> {
        restore()
        if (limit <= 0) return emptyList()
        val result = ArrayList<SpooledChunk>()
        val it = sizes.entries.iterator()
        while (result.size < limit && it.hasNext()) {
            val (base, size) = it.next()
            val json = File(root, "$base.json")
            val opus = File(root, "$base.opus")
            // Половину пары не посылаем. Она не должна загораживать очередь.
            if (!json.isFile || !opus.isFile) {
                it.remove()
                byteCount -= size
                cachedCount = sizes.size
                continue
            }
            val (ns, mySeq) = parseName(base)
            result.add(SpooledChunk(opus, ns, mySeq, size, readDeviceTimeMs(json)))
        }
        return result
    }

    /** Только после ответа ПК. Повторный вызов не меняет счётчики. */
    @Synchronized
    fun drop(chunk: SpooledChunk) {
        restore()
        val base = chunk.path.nameWithoutExtension
        require(chunk.path.parentFile == root && CHUNK_NAME.matches(base))
        if (chunk.path.exists() && !chunk.path.delete()) {
            throw java.io.IOException("Не удалось освободить место для записи")
        }
        File(root, "$base.json").delete()
        forget(base)
    }

    @Synchronized
    fun count(): Int {
        restore()
        return sizes.size
    }

    @Synchronized
    fun totalBytes(): Long {
        restore()
        return byteCount
    }

    /** Удаляем по одному старому фрагменту без повторных обходов всего диска. */
    private fun enforceLimit() {
        while (byteCount > maxBytes) {
            val oldest = pending(1).firstOrNull() ?: break
            drop(oldest)
            droppedOld++
        }
    }

    /** Атомарная запись: во временный файл, затем переименование. */
    private fun atomicWrite(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(bytes)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            // Переименование не вышло (например, файл залокан антивирусом) —
            // пишем напрямую: лучше неатомарно, чем потерять фрагмент.
            target.writeBytes(bytes)
            tmp.delete()
        }
    }

    private fun parseName(jsonName: String): Pair<Long, Int> {
        val parts = jsonName.removeSuffix(".json").split("_")
        val ns = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val mySeq = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return ns to mySeq
    }

    private fun readDeviceTimeMs(jsonFile: File): Long? {
        val text = try {
            jsonFile.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            return null
        }
        return DEVICE_TIME.find(text)?.groupValues?.get(1)?.toLongOrNull()
    }
}
