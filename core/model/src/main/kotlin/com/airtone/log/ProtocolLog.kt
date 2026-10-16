package com.airtone.log

import java.io.Closeable
import java.io.File
import java.io.FileWriter
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * What part of the stack an entry came from.
 *
 * `HEALTH` is the periodic vital-signs line — battery, thermals, CPU, radio and
 * the session counters — which is what makes a finished soak analysable rather
 * than merely finished. `grep HEALTH` on an export gives one row per 30 s.
 */
enum class LogCategory { MDNS, SSDP, RTSP, UPNP, HTTP, RTP, SYNC, RETX, AUDIO, NET, ROUTE, HEALTH }

/**
 * One logged event.
 *
 * The timestamp is monotonic milliseconds since the log was created, not wall
 * clock: the point of this log is reconstructing the order and spacing of
 * events around a dropout, and a wall clock can step sideways mid-session. The
 * absolute time is on the `session started` line above the entry.
 */
class LogEntry(
    val elapsedMillis: Long,
    val category: LogCategory,
    val message: String,
)

/**
 * Protocol events, written to a rotating file and exportable as text.
 *
 * Every failure mode in this app is silent — a receiver will complete the
 * handshake, report itself playing and emit nothing — so being able to
 * reconstruct a session after the fact is the difference between diagnosing a
 * dropout and guessing at it. A 4-hour session outlives anything that would fit
 * in memory, so the record lives on disk.
 *
 * **Callers never touch the disk.** [log] appends to a bounded queue and
 * returns; one background thread does the writing. That matters because the
 * callers include the audio and control threads, where a blocked write would
 * become an audible gap. If the queue ever fills, entries are dropped rather
 * than blocking the caller, and the count is reported in the export header.
 *
 * **Writes are batched** — up to [batchSize] entries, or whatever has arrived
 * when [flushIntervalMillis] elapses. Flash writes are expensive and battery is
 * a stated requirement of this project, so the log must not wake the storage
 * for every line.
 *
 * Two files are kept, each capped at [maxFileBytes]: the current one and the
 * one before it. That bounds disk use at roughly twice the cap, ~50 MB at the
 * default, which is weeks of streaming.
 *
 * **A new process appends** rather than starting the file afresh: the session
 * worth reading is usually the one before an app update or a crash restarted
 * the process, and truncating on start would throw exactly that one away.
 */
class ProtocolLog(
    directory: File,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val flushIntervalMillis: Long = DEFAULT_FLUSH_INTERVAL_MILLIS,
    queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
    /** Mirrors entries as they arrive, e.g. to logcat. */
    private val mirror: (LogEntry) -> Unit = {},
) : Closeable {

    /** The file being written now. */
    val currentFile = File(directory, "airtone-log.txt")

    /** The one before it, kept so a rotation mid-session does not lose the lead-up. */
    val previousFile = File(directory, "airtone-log.1.txt")

    private val queue = ArrayBlockingQueue<LogEntry>(queueCapacity)
    private val flushRequests = ConcurrentLinkedQueue<CountDownLatch>()

    private val originNanos = System.nanoTime()
    private val originWallMillis = System.currentTimeMillis()

    /** Entries dropped because the writer could not keep up. */
    private val droppedEntries = AtomicLong()

    /** How many times the log has rolled over, i.e. how much history is gone. */
    private val rotations = AtomicLong()

    @Volatile
    private var running = true

    private val writerThread = Thread(::writeLoop, "airtone-log").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
    }

    init {
        directory.mkdirs()
        runCatching { currentFile.appendText(sessionLine()) }
        writerThread.start()
    }

    fun log(category: LogCategory, message: String) {
        val entry = LogEntry(
            elapsedMillis = (System.nanoTime() - originNanos) / 1_000_000,
            category = category,
            message = redactSecrets(message),
        )
        // Never block the caller: an audio thread waiting on a log write would
        // be an audible gap. A dropped entry is the cheaper failure.
        if (!queue.offer(entry)) droppedEntries.incrementAndGet()
        mirror(entry)
    }

    /**
     * Adapts a category to the `(String) -> Unit` sink the protocol and audio
     * layers already take, so those modules stay unaware of this class.
     */
    fun sinkFor(category: LogCategory): (String) -> Unit = { log(category, it) }

    /** Bytes on disk across both files. */
    val sizeBytes: Long get() = currentFile.length() + previousFile.length()

    /** Waits for everything logged so far to reach the disk. */
    fun flush() {
        if (!writerThread.isAlive) return
        val latch = CountDownLatch(1)
        flushRequests.add(latch)
        writerThread.interrupt() // stop waiting on the queue and service it now
        latch.await(FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    /**
     * Writes the whole record — older file first — to a destination the user
     * chose. Streamed rather than returned as a string: this can be megabytes.
     */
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

        for (file in listOf(previousFile, currentFile)) {
            if (file.isFile) file.inputStream().use { it.copyTo(out) }
        }
        out.flush()
    }

    override fun close() {
        running = false
        writerThread.interrupt()
        writerThread.join(FLUSH_TIMEOUT_SECONDS * 1000)
    }

    // -- writer thread -------------------------------------------------------

    private fun writeLoop() {
        val batch = ArrayList<LogEntry>(batchSize)
        while (true) {
            // Waking on a timer rather than per entry is the batching: entries
            // logged in between simply accumulate in the queue.
            val first = try {
                queue.poll(flushIntervalMillis, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                // flush() or close() asking for attention, not an error.
                queue.poll()
            }

            if (first != null) {
                batch.add(first)
                queue.drainTo(batch, batchSize - 1)
                append(batch)
                batch.clear()
            }

            // Only signal waiters once the queue is actually empty, or a flush
            // could return with entries still pending.
            if (queue.isEmpty()) {
                while (true) (flushRequests.poll() ?: break).countDown()
            }

            if (!running && queue.isEmpty()) break
        }
        while (true) (flushRequests.poll() ?: break).countDown()
    }

    /**
     * The file is opened and closed per batch rather than held open. At one
     * write every couple of seconds the extra syscalls are irrelevant, and
     * nothing has to own a file handle across a rotation or a crash.
     */
    private fun append(batch: List<LogEntry>) {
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
            currentFile.renameTo(previousFile)
            rotations.incrementAndGet()
            // A rotated file has to be self-describing, so it opens with the
            // line its relative times count from.
            currentFile.writeText(sessionLine())
        }
    }

    private fun sessionLine() =
        "# AirTone log file, session started ${formatWallClock(originWallMillis)}\n"

    private companion object {
        /** Two files at this cap bound disk use at ~50 MB. */
        const val DEFAULT_MAX_FILE_BYTES = 25L * 1024 * 1024

        /** Entries per disk write, when they arrive faster than the timer. */
        const val DEFAULT_BATCH_SIZE = 128

        /** How long an entry may sit in memory before it is written. */
        const val DEFAULT_FLUSH_INTERVAL_MILLIS = 2_000L

        /**
         * Deep enough that dropping should never happen in practice.
         *
         * The slot array is the only cost paid up front — 50k references, a few
         * hundred KB. The entries themselves are allocated by the caller either
         * way; a deeper queue just means a stalled disk retains them instead of
         * discarding them. If it ever did fill, that is ~10 MB held briefly.
         */
        const val DEFAULT_QUEUE_CAPACITY = 50_000

        const val FLUSH_TIMEOUT_SECONDS = 2L

        val WALL_CLOCK: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

        fun formatWallClock(millis: Long): String =
            WALL_CLOCK.format(Instant.ofEpochMilli(millis))

        fun format(entry: LogEntry): String = "%10.3f %-6s %s".format(
            entry.elapsedMillis / 1000.0,
            entry.category,
            entry.message,
        )
    }
}

/**
 * Strips credentials before an entry is queued, so a saved log can be shared
 * without thinking about it. Redacting at write time rather than at export
 * means the secret never reaches the disk at all.
 *
 * The digest `response` is the hash of the password; `Authorization` carries it
 * whole. Both are logged verbatim otherwise, because a failed handshake is
 * usually only diagnosable from the exact headers that were sent.
 */
internal fun redactSecrets(message: String): String = message
    .replace(RESPONSE, "response=\"<redacted>\"")
    .replace(AUTHORIZATION, "Authorization=<redacted>")

private val RESPONSE = Regex("""response="[^"]*"""")
private val AUTHORIZATION = Regex("""Authorization=\S+""")
