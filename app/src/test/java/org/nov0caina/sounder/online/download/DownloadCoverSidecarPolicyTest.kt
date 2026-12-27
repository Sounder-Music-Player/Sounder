package org.nov0caina.sounder.online.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadCoverSidecarPolicyTest {

    private val sampleCoverBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())

    @Test
    fun shouldWriteSidecarCover_returnsFalseWhenArtworkWasEmbedded() {
        assertFalse(DownloadWorker.shouldWriteSidecarCover(sampleCoverBytes, tagsWritten = true))
    }

    @Test
    fun shouldWriteSidecarCover_returnsTrueAsFallbackWhenTagWriteFailed() {
        assertTrue(DownloadWorker.shouldWriteSidecarCover(sampleCoverBytes, tagsWritten = false))
    }

    @Test
    fun shouldWriteSidecarCover_returnsFalseWhenCoverBytesAreNullOrEmpty() {
        assertFalse(DownloadWorker.shouldWriteSidecarCover(null, tagsWritten = false))
        assertFalse(DownloadWorker.shouldWriteSidecarCover(byteArrayOf(), tagsWritten = false))
        assertFalse(DownloadWorker.shouldWriteSidecarCover(null, tagsWritten = true))
        assertFalse(DownloadWorker.shouldWriteSidecarCover(byteArrayOf(), tagsWritten = true))
    }
}
