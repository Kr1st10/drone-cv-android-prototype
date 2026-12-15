package ru.university.dronecv.diagnostics

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.nio.charset.CodingErrorAction
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

internal interface CheckpointBackend<T> {
    fun load(): T?
    fun save(value: T)
    fun clear()
}

/** Serializes I/O and discards results from revisions superseded on the owner thread. */
internal class CheckpointCoordinator<T>(private val backend: CheckpointBackend<T>,
    private val worker: Executor, private val owner: Executor) {
    private val revision = AtomicLong()
    fun load(done: (Result<T?>) -> Unit) {
        val expected = revision.get()
        worker.execute {
            if (revision.get() != expected) return@execute
            val result = runCatching { backend.load() }
            owner.execute { if (revision.get() == expected) done(result) }
        }
    }
    fun save(value: T, done: (Result<Unit>) -> Unit) {
        val expected = revision.incrementAndGet()
        worker.execute {
            if (revision.get() != expected) return@execute
            val result = runCatching { backend.save(value) }
            owner.execute { if (revision.get() == expected) done(result) }
        }
    }
    fun clear(done: (Result<Unit>) -> Unit = {}) {
        val expected = revision.incrementAndGet()
        worker.execute {
            if (revision.get() != expected) return@execute
            val result = runCatching { backend.clear() }
            owner.execute { if (revision.get() == expected) done(result) }
        }
    }
}

internal object PracticalCheckpointWorker {
    val executor: Executor = Executors.newSingleThreadExecutor { task -> Thread(task, "PracticalCheckpoint").apply { isDaemon = true } }
}

internal class AndroidPracticalCheckpoint(file: File) : CheckpointBackend<PracticalProfileCandidate> {
    private val atomic = AtomicFile(file)
    override fun load(): PracticalProfileCandidate? {
        if (!atomic.baseFile.exists() && !File(atomic.baseFile.path + ".bak").exists()) return null
        val bytes = atomic.openRead().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (out.size() + n > PracticalProfileCheckpoint.MAX_BYTES) throw IOException("Профиль больше 64 КиБ")
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        val result = PracticalProfileCheckpoint.decode(text)
        return result.profile ?: throw IOException("Некорректный сохранённый профиль: ${result.issues.joinToString()}")
    }
    override fun save(value: PracticalProfileCandidate) {
        val bytes = PracticalProfileCheckpoint.encode(value).toByteArray(Charsets.UTF_8)
        if (bytes.size > PracticalProfileCheckpoint.MAX_BYTES) throw IOException("Профиль больше 64 КиБ")
        val stream = atomic.startWrite()
        try { stream.write(bytes); atomic.finishWrite(stream) } catch (error: Throwable) { atomic.failWrite(stream); throw error }
    }
    override fun clear() {
        atomic.delete()
        if (listOf(atomic.baseFile, File(atomic.baseFile.path + ".bak"), File(atomic.baseFile.path + ".new")).any { it.exists() })
            throw IOException("Не удалось удалить сохранённый профиль")
    }
}

internal class AndroidPlanarCheckpoint(file: File) : CheckpointBackend<PlanarPracticalProfileCandidate> {
    private val atomic = AtomicFile(file)
    override fun load(): PlanarPracticalProfileCandidate? {
        if (!atomic.baseFile.exists() && !File(atomic.baseFile.path + ".bak").exists()) return null
        val bytes = atomic.openRead().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (out.size() + n > PlanarProfileCheckpoint.MAX_BYTES) throw IOException("Профиль больше 64 КиБ")
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        val result = PlanarProfileCheckpoint.decode(text)
        return result.profile ?: throw IOException("Некорректный сохранённый профиль: ${result.issues.joinToString()}")
    }
    override fun save(value: PlanarPracticalProfileCandidate) {
        val bytes = PlanarProfileCheckpoint.encode(value).toByteArray(Charsets.UTF_8)
        if (bytes.size > PlanarProfileCheckpoint.MAX_BYTES) throw IOException("Профиль больше 64 КиБ")
        val stream = atomic.startWrite()
        try { stream.write(bytes); atomic.finishWrite(stream) } catch (error: Throwable) { atomic.failWrite(stream); throw error }
    }
    override fun clear() {
        atomic.delete()
        if (listOf(atomic.baseFile, File(atomic.baseFile.path + ".bak"), File(atomic.baseFile.path + ".new")).any { it.exists() })
            throw IOException("Не удалось удалить сохранённый профиль")
    }
}

/** Legacy remains intact until an explicitly requested reset. A corrupt bank never falls back. */
internal class AndroidPlanarProfileBank(private val bankFile: File, private val legacyFile: File) : CheckpointBackend<List<PlanarPracticalProfileCandidate>> {
    private val atomic = AtomicFile(bankFile)
    override fun load(): List<PlanarPracticalProfileCandidate> {
        if (!bankFile.exists() && !File(bankFile.path + ".bak").exists() && !File(bankFile.path + ".new").exists()) {
            return AndroidPlanarCheckpoint(legacyFile).load()?.let(::listOf) ?: emptyList()
        }
        val bytes = atomic.openRead().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (out.size() + n > PlanarProfileBank.MAX_BYTES) throw IOException("Банк профилей больше допустимого")
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        return PlanarProfileBank.decode(text)
    }
    override fun save(value: List<PlanarPracticalProfileCandidate>) {
        val bytes = PlanarProfileBank.encode(value).toByteArray(Charsets.UTF_8)
        val stream = atomic.startWrite()
        try { stream.write(bytes); atomic.finishWrite(stream) } catch (error: Throwable) { atomic.failWrite(stream); throw error }
    }
    override fun clear() {
        atomic.delete()
        AndroidPlanarCheckpoint(legacyFile).clear()
        if (listOf(bankFile, File(bankFile.path + ".bak"), File(bankFile.path + ".new")).any { it.exists() })
            throw IOException("Не удалось удалить банк профилей")
    }
}
