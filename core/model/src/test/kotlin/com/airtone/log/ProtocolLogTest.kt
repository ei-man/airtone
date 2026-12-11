package com.airtone.log

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProtocolLogTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun log(
        maxFileBytes: Long = 1024 * 1024,
        queueCapacity: Int = 256,
        mirror: (LogEntry) -> Unit = {},
    ) = ProtocolLog(
        directory = folder.root,
        maxFileBytes = maxFileBytes,
        queueCapacity = queueCapacity,
        // Long enough that nothing is written on the timer: every test that
        // wants bytes on disk asks for them, so there is nothing to race with.
        flushIntervalMillis = 60_000,
        mirror = mirror,
    )

    @Test
    fun writesEntriesToDiskInOrder() {
        val log = log()
        log.log(LogCategory.RTSP, "first")
        log.log(LogCategory.RTP, "second")
        log.flush()

        val lines = log.currentFile.readLines().filterNot { it.startsWith("#") }
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("RTSP") && lines[0].endsWith("first"))
        assertTrue(lines[1].contains("RTP") && lines[1].endsWith("second"))
        log.close()
    }

    @Test
    fun loggingDoesNotWriteUntilFlushed() {
        val log = log()
        log.log(LogCategory.AUDIO, "queued")

        // The whole point of the queue: the caller returns before the disk is
        // touched. Nothing about this entry should exist on disk yet.
        assertFalse(log.currentFile.exists() && log.currentFile.readText().contains("queued"))
        log.flush()
        assertTrue(log.currentFile.readText().contains("queued"))
        log.close()
    }

    @Test
    fun aRestartKeepsTheEarlierSession() {
        log().apply {
            log(LogCategory.RTP, "before the restart")
            close()
        }
        val log = log()
        log.log(LogCategory.RTP, "after the restart")
        log.flush()

        val text = log.currentFile.readText()
        assertTrue(text.indexOf("before the restart") in 0 until text.indexOf("after the restart"))
        assertEquals(2, text.lines().count { it.contains("session started") })
        log.close()
    }

    @Test
    fun rotatesWhenTheFileGrowsPastTheCap() {
        val log = log(maxFileBytes = 512)
        repeat(40) { log.log(LogCategory.NET, "entry $it padded out to force a rotation") }
        log.flush()

        assertTrue("the previous file should exist after rotating", log.previousFile.isFile)
        assertTrue("the new file should be small", log.currentFile.length() < 512)
        log.close()
    }

    @Test
    fun exportContainsBothFilesOldestFirst() {
        // ~800 bytes of entries against a 600-byte cap: exactly one rotation
        // however the writer happens to batch them, so both ends survive.
        val log = log(maxFileBytes = 600)
        repeat(30) { log.log(LogCategory.SYNC, "entry $it") }
        log.flush()

        val exported = ByteArrayOutputStream().also { log.writeTo(it) }.toString()
        val firstIndex = exported.indexOf("entry 0")
        val lastIndex = exported.indexOf("entry 29")
        assertTrue("both ends of the session should survive", firstIndex >= 0 && lastIndex >= 0)
        assertTrue("older entries must come first", firstIndex < lastIndex)
        assertTrue(exported.contains("rotation(s)"))
        log.close()
    }

    @Test
    fun exportSaysSoWhenNothingWasLost() {
        val log = log()
        log.log(LogCategory.NET, "only one")
        val exported = ByteArrayOutputStream().also { log.writeTo(it) }.toString()

        assertFalse(exported.contains("dropped"))
        assertFalse(exported.contains("rotation"))
        assertTrue(exported.contains("only one"))
        log.close()
    }

    @Test
    fun redactsDigestCredentials() {
        val log = log()
        log.log(
            LogCategory.RTSP,
            """--> OPTIONS * Authorization=Digest,username="iTunes",response="deadbeef1234"""",
        )
        log.flush()

        val written = log.currentFile.readText()
        assertFalse("the password hash must never reach the disk", written.contains("deadbeef1234"))
        assertTrue(written.contains("<redacted>"))
        // The rest of the line is what makes a failed handshake diagnosable.
        assertTrue(written.contains("--> OPTIONS *"))
        log.close()
    }

    @Test
    fun redactsBasicAndBearerAuthorizationHeaders() {
        val log = log()
        log.log(LogCategory.HTTP, "--> GET /stream Authorization: Basic dXNlcjpzZWNyZXQ=")
        log.log(LogCategory.HTTP, "--> GET /info Authorization=Bearer secret-jwt-token")
        log.flush()

        val written = log.currentFile.readText()
        assertFalse(written.contains("dXNlcjpzZWNyZXQ="))
        assertFalse(written.contains("secret-jwt-token"))
        assertTrue(written.contains("--> GET /stream"))
        assertTrue(written.contains("Authorization=<redacted>"))
        log.close()
    }

    @Test
    fun dropsRatherThanBlockingWhenTheWriterFallsBehind() {
        val log = log(queueCapacity = 4)
        repeat(200) { log.log(LogCategory.AUDIO, "entry $it") }
        log.flush()

        val exported = ByteArrayOutputStream().also { log.writeTo(it) }.toString()
        assertTrue("a full queue must be reported, not hidden", exported.contains("entries dropped"))
        log.close()
    }

    @Test
    fun sinkForTagsEveryEntryWithItsCategory() {
        val log = log()
        log.sinkFor(LogCategory.ROUTE)("route change")
        log.flush()

        // The category column is padded to a fixed width, so the gap between it
        // and the message is not a single space.
        assertTrue(Regex("""ROUTE\s+route change""").containsMatchIn(log.currentFile.readText()))
        log.close()
    }

    @Test
    fun mirrorSeesEveryEntryAsItArrives() {
        val seen = mutableListOf<String>()
        val log = log(mirror = { seen += it.message })
        log.log(LogCategory.ROUTE, "a")
        log.log(LogCategory.ROUTE, "b")

        // The mirror is live, so it does not wait for the batch to be written.
        assertEquals(listOf("a", "b"), seen)
        log.close()
    }

    @Test
    fun closeWritesWhatIsStillQueued() {
        val log = log()
        log.log(LogCategory.RTSP, "last words")
        log.close()

        assertTrue(log.currentFile.readText().contains("last words"))
    }
}
