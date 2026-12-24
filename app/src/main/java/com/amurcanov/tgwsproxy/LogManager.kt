package com.amurcanov.tgwsproxy

import android.app.Application
import android.content.Context
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicLong

class ProxyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        LogManager.initialize(this)
        observeUpdateSchedule(this)
    }
}

object AppLog {
    private fun emit(priority: Int, tag: String, message: String, error: Throwable?): Int {
        val detail = error?.let { throwable ->
            "\n${throwable.javaClass.simpleName}: ${throwable.message.orEmpty()}\n" +
                throwable.stackTrace.take(8).joinToString("\n") { "${it.className.substringAfterLast('.')}#${it.methodName}:${it.lineNumber}" } +
                throwable.cause?.let { "\nCause: ${it.javaClass.simpleName}: ${it.message.orEmpty()}" }.orEmpty()
        }.orEmpty()
        val safe = LogManager.record(priority, "$tag: $message$detail", essential = tag == "ProxyService")
        return Log.println(priority, tag, safe.removePrefix("$tag: ").take(4096))
    }
    fun d(tag: String, message: String, error: Throwable? = null) = emit(Log.DEBUG, tag, message, error)
    fun i(tag: String, message: String, error: Throwable? = null) = emit(Log.INFO, tag, message, error)
    fun w(tag: String, message: String, error: Throwable? = null) = emit(Log.WARN, tag, message, error)
    fun e(tag: String, message: String, error: Throwable? = null) = emit(Log.ERROR, tag, message, error)
}

/** Only sanitized entries reach this buffer. Never mutate a list published to collectors. */
internal class LogHistory {
    companion object { const val LIMIT = 500 }

    private val mutableLogs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs = mutableLogs.asStateFlow()
    private var revision = 0L
    @Volatile var clears = 0L
        private set

    @Synchronized fun append(batch: List<LogEntry>, startedAt: Long = clears) {
        if (batch.isNotEmpty() && startedAt == clears) publish(logs.value, batch)
    }

    @Synchronized fun restore(saved: List<LogEntry>) {
        // The process startup entry and any early service events already appear in logs.
        if (saved.isNotEmpty() && clears == 0L) publish(saved, logs.value)
    }

    private fun publish(first: List<LogEntry>, next: List<LogEntry>) {
        val result = ArrayList<LogEntry>(first.size + next.size)
        result.addAll(first)
        for (entry in next) {
            val last = result.lastOrNull()
            if (last != null && last.message == entry.message && last.priority == entry.priority) {
                result[result.lastIndex] = last.copy(
                    count = last.count + entry.count,
                    timestamp = entry.timestamp,
                    isEssential = last.isEssential || entry.isEssential,
                )
            } else result.add(entry)
        }
        revision++
        mutableLogs.value = if (result.size <= LIMIT) result else result.takeLast(LIMIT)
    }

    @Synchronized fun clear() {
        clears++
        revision++
        mutableLogs.value = emptyList()
    }

    @Synchronized fun snapshot(previous: Long): Pair<Long, List<LogEntry>>? =
        if (previous == revision) null else revision to logs.value

    /** Restore on startup, then batch changes without polling or starving a busy journal. */
    suspend fun watchChanges(batchMs: Long, savedRevision: () -> Long, write: () -> Unit) {
        logs.collect {
            val previous = savedRevision()
            if (snapshot(previous) == null) return@collect
            if (previous >= 0L) delay(batchMs)
            // A clear or an explicit save may have written the latest revision while waiting.
            if (snapshot(savedRevision()) != null) write()
        }
    }
}

object LogManager {
    private val history = LogHistory()
    val logs = history.logs
    private val keys = AtomicLong()
    @Volatile private var journal: Lazy<AtomicFile>? = null
    private var restored = false
    @Volatile private var persisted = -1L
    private val nativeLock = Any()
    private val diskLock = Any()
    private var nativeErrorReported = false
    private var diskErrorReported = false
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Synchronized fun initialize(context: Context) {
        if (journal != null) return
        val app = context.applicationContext
        journal = lazy { AtomicFile(File(app.filesDir, "diagnostics/journal.json")) }
        record(Log.INFO, "App process started - v${BuildConfig.VERSION_NAME}", essential = true)
        scope.launch {
            history.watchChanges(10_000L, { persisted }, ::saveJournal)
        }
    }

    private fun saveJournal(): Unit = synchronized(diskLock) {
        try {
            persist()
            diskErrorReported = false
        } catch (_: Exception) {
            if (!diskErrorReported) {
                diskErrorReported = true
                record(Log.WARN, "Journal could not be saved")
            }
        }
    }

    fun flushAsync() {
        scope.launch { saveJournal() }
    }

    // Called under diskLock, never holding the history lock for disk I/O or redaction.
    private fun restore(file: AtomicFile) {
        if (history.clears != 0L) return
        try {
            val saved = file.openRead().use { stream ->
                require(stream.channel.size() <= 8_000_000L)
                JSONArray(stream.bufferedReader().readText())
            }
            val entries = (maxOf(0, saved.length() - LogHistory.LIMIT) until saved.length()).map { index ->
                val item = saved.getJSONObject(index)
                val priority = item.getInt("priority")
                LogEntry("log_${keys.incrementAndGet()}", LogPrivacy.sanitize(item.getString("message")).take(2048),
                    item.optInt("count", 1), priority >= Log.ERROR, priority, item.optBoolean("essential"), item.getLong("time"))
            }
            history.restore(entries)
        } catch (_: FileNotFoundException) {
            // First launch. AtomicFile creates the parent directory on the first write.
        } catch (_: Exception) {
            if (history.clears == 0L) record(Log.WARN, "Journal history could not be restored")
        }
    }

    private fun entry(priority: Int, message: String, time: Long, essential: Boolean = false) =
        LogEntry("log_${keys.incrementAndGet()}", message.take(2048).trim(), 1, priority >= Log.ERROR,
            priority, essential || priority >= Log.WARN, time)

    /** Return the same scrubbed text for logcat so the caller never prints the original message. */
    fun record(priority: Int, message: String, time: Long = System.currentTimeMillis(), essential: Boolean = false): String {
        val startedAt = history.clears
        val safe = LogPrivacy.sanitize(message)
        val event = entry(priority, safe, time, essential)
        if (event.message.isNotEmpty()) history.append(listOf(event), startedAt)
        return safe
    }

    fun captureNative() = synchronized(nativeLock) {
        try {
            val startedAt = history.clears
            val raw = NativeProxy.drainLogs()
            if (raw.isBlank()) return@synchronized
            val lines = JSONArray(raw)
            val batch = ArrayList<LogEntry>(lines.length())
            var previous: String? = null
            var safe = ""
            for (i in 0 until lines.length()) {
                val line = lines.getJSONArray(i)
                val text = line.getString(1)
                val priority = when {
                    text.startsWith("[ERROR]") -> Log.ERROR
                    text.startsWith("[WARN]") -> Log.WARN
                    text.startsWith("[DEBUG]") -> Log.DEBUG
                    else -> Log.INFO
                }
                if (text != previous) {
                    safe = LogPrivacy.sanitize("Rust: $text")
                    previous = text
                }
                batch.add(entry(priority, safe, line.optLong(0).takeIf { it > 0 } ?: System.currentTimeMillis()))
            }
            history.append(batch, startedAt)
            nativeErrorReported = false
        } catch (e: Exception) { reportNativeFailure(e) }
        catch (e: LinkageError) { reportNativeFailure(e) }
    }

    private fun reportNativeFailure(error: Throwable) {
        if (!nativeErrorReported) {
            nativeErrorReported = true
            record(Log.ERROR, "Native log collector unavailable: ${error.javaClass.simpleName}")
        }
    }

    /** Run on a worker. Discard any queued lines from before the clear as well. */
    fun clearLogs() {
        synchronized(nativeLock) {
            if (ProxyService.isRunning.value) {
                try { NativeProxy.drainLogs() }
                catch (_: Exception) { /* Keep clearing the local history. */ }
                catch (_: LinkageError) { /* Native library unavailable. */ }
            }
            history.clear()
        }
        saveJournal()
    }

    fun persist() = synchronized(diskLock) disk@{
        val file = journal?.value ?: return@disk
        // The first writer also reads the old journal, including when clear races startup.
        if (!restored) {
            restore(file)
            restored = true
        }
        val (snapshot, entries) = history.snapshot(persisted) ?: return@disk
        val array = JSONArray()
        for (entry in entries) array.put(JSONObject().apply {
            put("message", entry.message); put("time", entry.timestamp); put("count", entry.count)
            put("priority", entry.priority); put("essential", entry.isEssential)
        })
        val output = file.startWrite()
        try {
            output.write(array.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(output)
            persisted = snapshot
        } catch (error: Exception) { file.failWrite(output); throw error }
    }
}
