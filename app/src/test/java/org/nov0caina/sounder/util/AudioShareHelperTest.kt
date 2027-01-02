package org.nov0caina.sounder.util

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AudioShareHelperTest {

    @Before
    fun setUp() {
        AudioShareHelper.isShareInProgress.set(false)
    }

    @After
    fun tearDown() {
        AudioShareHelper.isShareInProgress.set(false)
    }

    @Test
    fun `detectContainer identifies MP4 OGG WebM MP3 and FLAC headers accurately`() {
        val tempDir = Files.createTempDirectory("audio_share_test").toFile()

        val mp4 = File(tempDir, "song.m4a").apply {
            writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'M'.code.toByte(), '4'.code.toByte(), 'A'.code.toByte(), ' '.code.toByte()))
        }
        val ogg = File(tempDir, "song.opus").apply {
            writeBytes(byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte(), 0, 2, 0, 0, 0, 0, 0, 0))
        }
        val webm = File(tempDir, "legacy.opus").apply {
            writeBytes(byteArrayOf(0x1A.toByte(), 0x45.toByte(), 0xDF.toByte(), 0xA3.toByte(), 0x9F.toByte(), 0x42, 0x86.toByte(), 0x81.toByte(), 1, 0, 0, 0))
        }
        val mp3 = File(tempDir, "song.mp3").apply {
            writeBytes(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0, 0, 0, 0, 0, 0))
        }
        val flac = File(tempDir, "song.flac").apply {
            writeBytes(byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte(), 0, 0, 0, 0x22, 0, 0, 0, 0))
        }

        assertEquals(AudioShareHelper.AudioContainer.MP4, AudioShareHelper.detectContainer(mp4))
        assertEquals("audio/mp4", AudioShareHelper.mimeTypeForContainer(AudioShareHelper.AudioContainer.MP4, "m4a"))

        assertEquals(AudioShareHelper.AudioContainer.OGG, AudioShareHelper.detectContainer(ogg))
        assertEquals("audio/ogg", AudioShareHelper.mimeTypeForContainer(AudioShareHelper.AudioContainer.OGG, "opus"))

        assertEquals(AudioShareHelper.AudioContainer.WEBM, AudioShareHelper.detectContainer(webm))
        assertEquals("audio/webm", AudioShareHelper.mimeTypeForContainer(AudioShareHelper.AudioContainer.WEBM, "opus"))

        assertEquals(AudioShareHelper.AudioContainer.MP3, AudioShareHelper.detectContainer(mp3))
        assertEquals("audio/mpeg", AudioShareHelper.mimeTypeForContainer(AudioShareHelper.AudioContainer.MP3, "mp3"))

        assertEquals(AudioShareHelper.AudioContainer.FLAC, AudioShareHelper.detectContainer(flac))
        assertEquals("audio/flac", AudioShareHelper.mimeTypeForContainer(AudioShareHelper.AudioContainer.FLAC, "flac"))
    }

    @Test
    fun `resolveOnlineShareUrl returns canonical YouTube Music link for valid trackId`() {
        assertEquals(
            "https://music.youtube.com/watch?v=abc123XYZ",
            AudioShareHelper.resolveOnlineShareUrl(
                trackId = "abc123XYZ",
                rawUri = "https://rr1---sn-example.googlevideo.com/videoplayback?expire=999999&sig=long",
            )
        )
        assertEquals(
            "https://music.youtube.com/watch?v=abc123XYZ",
            AudioShareHelper.resolveOnlineShareUrl(
                trackId = "abc123XYZ",
                rawUri = "sounder://stream/abc123XYZ",
            )
        )
    }

    @Test
    fun `resolveOnlineShareUrl falls back to raw http URI only when trackId is blank`() {
        assertEquals(
            "https://example.com/track.m4a",
            AudioShareHelper.resolveOnlineShareUrl(
                trackId = "   ",
                rawUri = "https://example.com/track.m4a",
            )
        )
        assertNull(
            AudioShareHelper.resolveOnlineShareUrl(
                trackId = "",
                rawUri = "sounder://stream/abc123XYZ",
            )
        )
    }

    @Test
    fun `findTrackedDownloadFile resolves direct and legacy path keys`() {
        val tempDir = Files.createTempDirectory("audio_share_store_direct").toFile()
        try {
            val file = File(tempDir, "01 - Track.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val byId = mapOf("vid1" to file.absolutePath)
            val byLegacyKey = mapOf("path_vid2" to file.absolutePath)

            assertEquals(file.absolutePath, AudioShareHelper.findTrackedDownloadFile(byId, "vid1", "Other", "Other")?.absolutePath)
            assertEquals(file.absolutePath, AudioShareHelper.findTrackedDownloadFile(byLegacyKey, "vid2", "Other", "Other")?.absolutePath)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `findTrackedDownloadFile matches normalized metadata and skips metadata keys`() {
        val tempDir = Files.createTempDirectory("audio_share_store_match").toFile()
        try {
            val trackDir = File(tempDir, "Daft Punk/Discovery").apply { mkdirs() }
            val audioFile = File(trackDir, "01 - One More Time.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val storeEntries = mapOf(
                "queued_network_order" to "[{\"id\":\"vid1\"}]",
                "pending_track_vid1" to audioFile.absolutePath,
                "other_id" to audioFile.absolutePath,
            )

            val matched = AudioShareHelper.findTrackedDownloadFile(
                storeEntries = storeEntries,
                trackId = "vid_new",
                title = "One More Time (Official Video)",
                artist = "Daft Punk",
            )
            assertEquals(audioFile.absolutePath, matched?.absolutePath)

            val skippedPending = AudioShareHelper.findTrackedDownloadFile(
                storeEntries = mapOf(
                    "queued_network_order" to audioFile.absolutePath,
                    "pending_track_vid1" to audioFile.absolutePath,
                ),
                trackId = "vid_new",
                title = "One More Time",
                artist = "Daft Punk",
            )
            assertNull(skippedPending)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `findTrackedDownloadFile returns null for missing or empty files`() {
        val tempDir = Files.createTempDirectory("audio_share_store_empty").toFile()
        try {
            val emptyFile = File(tempDir, "empty.m4a").apply { writeBytes(byteArrayOf()) }
            val missingFile = File(tempDir, "missing.m4a")
            val storeEntries = mapOf(
                "empty_id" to emptyFile.absolutePath,
                "missing_id" to missingFile.absolutePath,
            )

            assertNull(AudioShareHelper.findTrackedDownloadFile(storeEntries, "empty_id", "Empty", "Artist"))
            assertNull(AudioShareHelper.findTrackedDownloadFile(storeEntries, "missing_id", "Missing", "Artist"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `launchSingleFlight ignores concurrent call and resets after completion`() = runBlocking {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val doneFirst = CompletableDeferred<Unit>()
            val doneThird = CompletableDeferred<Unit>()
            val executions = AtomicInteger(0)

            val firstLaunched = AudioShareHelper.launchSingleFlight(testScope) {
                executions.incrementAndGet()
                started.complete(Unit)
                release.await()
                doneFirst.complete(Unit)
            }
            assertTrue(firstLaunched)
            started.await()

            val duplicateLaunched = AudioShareHelper.launchSingleFlight(testScope) {
                executions.incrementAndGet()
            }
            assertFalse(duplicateLaunched)

            release.complete(Unit)
            doneFirst.await()

            // Wait briefly for finally block to clear the flag after doneFirst.complete
            val deadline = System.currentTimeMillis() + 1_000L
            while (AudioShareHelper.isShareInProgress.get() && System.currentTimeMillis() < deadline) {
                Thread.yield()
            }
            assertFalse(AudioShareHelper.isShareInProgress.get())

            val thirdLaunched = AudioShareHelper.launchSingleFlight(testScope) {
                executions.incrementAndGet()
                doneThird.complete(Unit)
            }
            assertTrue(thirdLaunched)
            doneThird.await()
            assertEquals(2, executions.get())
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun `launchSingleFlight resets guard when block throws exception`() = runBlocking {
        val failureHandled = CompletableDeferred<Throwable>()
        val handler = CoroutineExceptionHandler { _, throwable ->
            failureHandled.complete(throwable)
        }
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
        try {
            val firstLaunched = AudioShareHelper.launchSingleFlight(testScope) {
                throw IllegalStateException("Simulated share failure")
            }
            assertTrue(firstLaunched)
            failureHandled.await()

            val deadline = System.currentTimeMillis() + 1_000L
            while (AudioShareHelper.isShareInProgress.get() && System.currentTimeMillis() < deadline) {
                Thread.yield()
            }
            assertFalse(AudioShareHelper.isShareInProgress.get())

            val recoveryDone = CompletableDeferred<Unit>()
            val secondLaunched = AudioShareHelper.launchSingleFlight(testScope) {
                recoveryDone.complete(Unit)
            }
            assertTrue(secondLaunched)
            recoveryDone.await()
        } finally {
            testScope.cancel()
        }
    }
}
