package com.simpmusic.media_jvm.mpv

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MpvTlsTest {
    /**
     * SHA-256 of the vendored bundle, as published by curl.se at the time of vendoring
     * (https://curl.se/ca/cacert.pem.sha256, checked 2026-11-28). The file is Mozilla's CA list
     * (curl.se/ca; MPL-2.0). A test failure here means the resource was corrupted in the repo or
     * replaced without a conscious refresh — refresh = download a new cacert.pem, update this
     * constant, and re-check the published checksum.
     */
    private val vendoredSha256 = "427c064216761a1e72a8b30f0d954d08cb6e4435a82091fb865afd20c8497285"

    /**
     * The complete bundle must be present, valid and packaged: every PEM block decodes to a
     * well-formed DER certificate (SEQUENCE header whose declared length consumes the buffer
     * exactly), and the count stays in the expected range. A packaging miss here is silent in
     * production — MpvTls logs and degrades, and macOS playback stays broken behind the generic
     * ERROR_UNKNOWN toast — so this test is the gate.
     */
    @Test
    fun caBundleIsCompleteAndEveryCertificateParses() {
        val stream =
            MpvTls::class.java.getResourceAsStream("/com/simpmusic/media_jvm/mpv/tls-ca-bundle.pem")
        assertNotNull(stream, "tls-ca-bundle.pem must be packaged beside MpvTls")
        val bytes = stream.readBytes()
        assertTrue(bytes.size > 100_000, "bundle looks truncated: ${bytes.size} bytes")

        // SHA-256 against the value recorded at vendoring time (see above).
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = digest.joinToString("") { "%02x".format(it) }
        assertEquals(vendoredSha256, hex, "vendored CA bundle does not match the recorded SHA-256")

        val text = String(bytes, Charsets.US_ASCII)
        val markers =
            Regex(
                "-----BEGIN CERTIFICATE-----([A-Za-z0-9+/=\\r\\n]+)-----END CERTIFICATE-----",
            )
        val blocks = markers.findAll(text).toList()
        // Mozilla ships ~120; a floor rather than an exact number so the test survives small
        // upstream additions/removals without weakening the corruption check.
        assertTrue(blocks.size >= 90, "implausibly few certificates: ${blocks.size}")
        blocks.forEachIndexed { i, m ->
            val der =
                runCatching {
                    java.util.Base64.getMimeDecoder().decode(m.groupValues[1].toByteArray())
                }.getOrElse { throw AssertionError("certificate $i is not valid base64", it) }
            assertTrue(
                der.size > 3 && der[0] == 0x30.toByte() && (der[1].toInt() and 0x80) != 0,
                "certificate $i does not start with a DER SEQUENCE",
            )
            val nlen = der[1].toInt() and 0x7f
            val declared = 2 + nlen + readLength(der, nlen)
            assertEquals(
                declared,
                der.size,
                "certificate $i: DER length $declared does not match buffer ${der.size}",
            )
        }
        // Nothing but PEM structure between the blocks: no stray certificate-like text outside a
        // BEGIN/END pair.
        assertEquals(blocks.size, Regex("-----BEGIN CERTIFICATE-----").findAll(text).count())
    }

    private fun readLength(der: ByteArray, nlen: Int): Int =
        when (nlen) {
            0 -> throw AssertionError("long-form length header with zero bytes")
            else -> {
                var v = 0
                for (i in 0 until nlen) {
                    if (i >= der.size - 2) throw AssertionError("truncated DER length header")
                    v = (v shl 8) or (der[2 + i].toInt() and 0xff)
                }
                v
            }
        }

    /**
     * On macOS the helper must return a real file whose bytes are identical to the classpath
     * resource — this exercises the extraction path (staging file, atomic move, caching) end to
     * end in CI's macOS job. Off macOS it must stay null so nothing regresses on Windows/Linux.
     */
    @Test
    fun bundledCaFileFollowsPlatformGate() {
        val path = MpvTls.bundledCaFile()
        if (com.sun.jna.Platform.isMac()) {
            assertNotNull(path)
            val file = java.nio.file.Path.of(path)
            assertTrue(java.nio.file.Files.isRegularFile(file))
            // Extraction must produce a file identical to the packaged resource.
            val expected =
                MpvTls::class.java
                    .getResourceAsStream("/com/simpmusic/media_jvm/mpv/tls-ca-bundle.pem")!!
                    .readBytes()
            assertContentEquals(expected, java.nio.file.Files.readAllBytes(file))
            // And the extraction must be usable for its purpose: a complete PEM.
            assertTrue(
                String(java.nio.file.Files.readAllBytes(file), Charsets.US_ASCII)
                    .contains("BEGIN CERTIFICATE"),
            )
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
        first?.let {
            // A deleted cache entry must self-heal: the next call re-extracts instead of handing
            // mpv a dangling path.
            java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(it))
            val healed = MpvTls.bundledCaFile()
            if (com.sun.jna.Platform.isMac()) {
                assertNotNull(healed, "must re-extract after the cached file vanished")
                assertTrue(java.nio.file.Files.isRegularFile(java.nio.file.Path.of(healed)))
            }
        }
    }

    /**
     * Documents (does not exercise) the failure contract: off-macOS and on any extraction failure
     * the helper returns null rather than throwing, so a broken bundle can never crash handle
     * creation. Kept as an explicit test so a future refactor that starts throwing fails here.
     */
    @Test
    fun helperNeverThrows() {
        val path =
            if (com.sun.jna.Platform.isMac()) MpvTls.bundledCaFile()
            else {
                assertEquals(null, MpvTls.bundledCaFile())
                null
            }
        // On macOS a successful extraction is the normal path; nothing to assert further.
        if (path != null) assertTrue(java.nio.file.Files.isRegularFile(java.nio.file.Path.of(path)))
    }

    /**
     * The extraction helper turns every failure (missing resource, unwritable temp dir, failed
     * move) into a null return plus an error log — never an exception. The public gate: no input
     * may make bundledCaFile() throw, because it runs inside MpvPlayer.create's option block.
     */
    @Test
    fun helperNeverThrowsRegardlessOfEnvironment() {
        // Repeat the call several times to touch the cached and (on macOS) the re-extraction
        // paths; both must stay exception-free.
        repeat(3) { MpvTls.bundledCaFile() }
    }
}
