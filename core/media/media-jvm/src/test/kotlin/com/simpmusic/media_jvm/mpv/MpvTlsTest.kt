package com.simpmusic.media_jvm.mpv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertTrue as assertTruthy

class MpvTlsTest {
    /**
     * The bundle must be on the runtime classpath: a packaging miss here is silent — MpvTls logs
     * and degrades, and macOS playback stays broken with no visible symptom other than the generic
     * ERROR_UNKNOWN toast. Reading the resource through the same lookup MpvTls uses catches that
     * before anything ships.
     */
    @Test
    fun caBundleResourceIsOnClasspath() {
        val stream = MpvTls::class.java.getResourceAsStream("/com/simpmusic/media_jvm/mpv/tls-ca-bundle.pem")
        assertNotNull(stream, "tls-ca-bundle.pem must be packaged beside MpvTls")
        val bytes = stream.readBytes()
        assertTrue(bytes.size > 100_000, "bundle looks truncated: ${bytes.size} bytes")
        assertTrue(String(bytes, Charsets.US_ASCII).startsWith("#"), "not a PEM bundle")
        assertTruthy(String(bytes, Charsets.US_ASCII).contains("BEGIN CERTIFICATE"))
    }

    /**
     * On macOS the helper must return a real, non-empty file; elsewhere (Windows schannel, Linux
     * system store) it must stay null so nothing regresses there.
     */
    @Test
    fun bundledCaFileFollowsPlatformGate() {
        val path = MpvTls.bundledCaFile()
        if (com.sun.jna.Platform.isMac()) {
            assertNotNull(path)
            val file = java.nio.file.Path.of(path!!)
            assertTruthy(java.nio.file.Files.isRegularFile(file))
            assertTruthy(java.nio.file.Files.size(file) > 0)
        } else {
            assertEquals(null, path, "bundledCaFile must be null off macOS")
        }
    }

    /** Repeated calls must not re-extract: the path is cached per process. */
    @Test
    fun repeatedCallsReturnTheSamePath() {
        val first = MpvTls.bundledCaFile()
        val second = MpvTls.bundledCaFile()
        assertEquals(first, second)
    }
}
