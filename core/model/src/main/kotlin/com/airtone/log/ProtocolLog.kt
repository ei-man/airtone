package com.airtone.log

import java.io.Closeable
import java.io.File
import java.io.FileWriter
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * What part of the stack an entry came from. `HEALTH` is the periodic
 * vital-signs line: `grep HEALTH` gives one row per 30 s.
 */
enum class LogCategory { MDNS, SSDP, RTSP, UPNP, HTTP, RTP, SYNC, RETX, AUDIO, NET, ROUTE, HEALTH }

/**
 * One logged event. Monotonic milliseconds since the log was created, as a wall
 * clock can step mid-session; the absolute time is on the `session started` line.
 */
class LogEntry(
    val elapsedMillis: Long,
    val category: LogCategory,
    val message: String,
)

/**
 * Protocol events in two rotating files of [maxFileBytes], exportable as text.
 *
 * **Callers never touch the disk:** [log] queues and returns, as callers
 * include the audio thread; a full queue drops entries, counted in the export.
 * Writes are batched to spare storage wake-ups. A new process appends, as the
 * session worth reading is usually the one before a crash.
 */
class ProtocolLog(
    private val directory: File,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val flushIntervalMillis: Long = DEFAULT_FLUSH_INTERVAL_MILLIS,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    /** Mirrors entries as they arrive, e.g. to logcat. */
    private val mirror: (LogEntry) -> Unit = {},
) : Closeable {

    val currentFile = File(directory, "airtone-log.txt")

    /** The one before it, so a rotation doesn't lose the lead-up. */
    val previousFile = File(directory, "airtone-log.1.txt")

    private val queue = ArrayBlockingQueue<LogEntry>(queueCapacity)
    private val flushRequests = ConcurrentLinkedQueue<CountDownLatch>()
    private val fileLock = Any()

    private val originNanos = System.nanoTime()
    private val originWallMillis = System.currentTimeMillis()

    private val droppedEntries = AtomicLong()

    /** How many times the log has rolled over. */
    private val rotations = AtomicLong()

    @Volatile
    private var running = true

    private val writerThread = Thread(::writeLoop, "airtone-log").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
    }

    init {
        writerThread.start()
    }

    fun log(category: LogCategory, message: String) {
        val entry = LogEntry(
            elapsedMillis = (System.nanoTime() - originNanos) / 1_000_000,
            category = category,
            message = redactSecrets(message),
        )
        // Never block: a dropped entry beats an audible gap.
        if (!queue.offer(entry)) droppedEntries.incrementAndGet()
        mirror(entry)
    }

    /** The `(String) -> Unit` sink the protocol and audio layers take. */
    fun sinkFor(category: LogCategory): (String) -> Unit = { log(category, it) }

    val sizeBytes: Long get() = currentFile.length() + previousFile.length()

    /** Waits for everything logged so far to reach the disk. */
    fun flush() {
        if (!writerThread.isAlive) return
        val latch = CountDownLatch(1)
        flushRequests.add(latch)
        writerThread.interrupt() // stop waiting on the queue and service it now
        latch.await(FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    /** Writes the whole record, older file first; streamed, as it can be megabytes. */
    fun writeTo(out: OutputStream) {
        flush()
        val writer = out.bufferedWriter()
        writer.appendLine("AirTone protocol log")
        writer.appendLine("this session started ${formatWallClock(originWallMillis)}")
        writer.appendLine("exported       ${formatWallClock(System.currentTimeMillis())}")
        val dropped = droppedEntries.get()
        if (dropped > 0) writer.appendLine("$dropped entries dropped: the writer fell behind")
        val rolled = rotations.get()
        if (rolled > 0) writer.appendLine("$rolled rotation(s) this session: entries older than these files are gone")
        writer.appendLine("times are seconds since the nearest \"session started\" line above them")
        writer.appendLine()
        writer.flush()

        synchronized(fileLock) {
            for (file in listOf(previousFile, currentFile)) {
                if (file.isFile) file.inputStream().use { it.copyTo(out) }
            }
        }
        out.flush()
    }

    override fun close() {
        running = false
        writerThread.interrupt()
        writerThread.join(FLUSH_TIMEOUT_SECONDS * 1000)
    }

    private fun writeLoop() {
        // Touched here rather than in init so constructing AppContainer on the main thread stays free of disk I/O.
        synchronized(fileLock) {
            directory.mkdirs()
            runCatching { currentFile.appendText(sessionLine()) }
        }
        val batch = ArrayList<LogEntry>(batchSize)
        while (true) {
            if (queue.isEmpty()) {
                while (true) (flushRequests.poll() ?: break).countDown()
                if (!running) break
            }

            // Block without waking periodically while idle; coalesce only once an entry arrives.
            val first = try {
                queue.take()
            } catch (_: InterruptedException) {
                queue.poll()
            }

            if (first != null) {
                batch.add(first)
                queue.drainTo(batch, batchSize - batch.size)
                val deadlineNanos = System.nanoTime() + flushIntervalMillis * 1_000_000L
                while (running && flushRequests.isEmpty() && batch.size < batchSize) {
                    val remainingMillis = (deadlineNanos - System.nanoTime()) / 1_000_000L
                    if (remainingMillis <= 0) break
                    val next = try {
                        queue.poll(remainingMillis, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        break
                    } ?: break
                    batch.add(next)
                    queue.drainTo(batch, batchSize - batch.size)
                }
                append(batch)
                batch.clear()
            }
        }
        while (true) (flushRequests.poll() ?: break).countDown()
    }

    /** Opened per batch, so no handle has to survive a rotation or a crash. */
    private fun append(batch: List<LogEntry>) = synchronized(fileLock) {
        runCatching {
            FileWriter(currentFile, true).buffered().use { writer ->
                batch.forEach { writer.appendLine(format(it)) }
            }
        }
        if (currentFile.length() > maxFileBytes) rotate()
    }

    private fun rotate() {
        runCatching {
            previousFile.delete()
            if (currentFile.exists() && !currentFile.renameTo(previousFile)) return
            rotations.incrementAndGet()
            // A rotated file opens with the line its times count from.
            currentFile.writeText(sessionLine())
        }
    }

    private fun sessionLine() =
        "# AirTone log file, session started ${formatWallClock(originWallMillis)}\n"

    private companion object {
        /** Two files at this cap bound disk use at ~50 MB. */
        const val DEFAULT_MAX_FILE_BYTES = 25L * 1024 * 1024

        const val DEFAULT_BATCH_SIZE = 128

        const val DEFAULT_FLUSH_INTERVAL_MILLIS = 2_000L

        /** Deep enough never to drop; the slot array costs a few hundred KB. */
        const val DEFAULT_QUEUE_CAPACITY = 50_000

        const val FLUSH_TIMEOUT_SECONDS = 2L

        val WALL_CLOCK: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

        fun formatWallClock(millis: Long): String =
            WALL_CLOCK.format(Instant.ofEpochMilli(millis))

        fun format(entry: LogEntry): String = "%10.3f %-6s %s".format(
            Locale.US,
            entry.elapsedMillis / 1000.0,
            entry.category,
            entry.message,
        )
    }
}

/**
 * Strips credentials before an entry is queued, so they never reach the disk
 * and a log can be shared. Everything else is logged verbatim: a failed
 * handshake is diagnosed from its exact headers.
 */
internal fun redactSecrets(message: String): String = message
    .replace(RESPONSE, "response=\"<redacted>\"")
    .replace(AUTHORIZATION, "Authorization=<redacted>")

private val RESPONSE = Regex("""(?i)\bresponse="[^"]*"""")
// Digest headers use comma/space-separated key=value fields where `RESPONSE` strips the hash and preserves trailing headers.
private val AUTHORIZATION = Regex("""(?i)\bAuthorization(?:=|\s*:\s*)(?:(?:Basic|Bearer)\s+\S+|(?!Digest\b)\S+)""")
