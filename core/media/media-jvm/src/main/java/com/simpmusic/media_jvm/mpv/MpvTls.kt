package com.simpmusic.media_jvm.mpv

import com.maxrave.logger.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Supplies mpv's `tls-ca-file` on platforms where the TLS stack behind the bundled libmpv has no
 * reachable certificate store.
 *
 * The bundled libmpv speaks TLS through ffmpeg, and each platform slice uses a different backend:
 *
 *  - **Windows**: the shinchiro-built `libmpv-2.dll` is fully static and imports `CRYPT32`/`bcrypt`
 *    (schannel), so certificate verification reads the OS trust store. Nothing to do.
 *  - **Linux**: `libavformat` links GnuTLS, whose default trust file is the compile-time Linux path
 *    (`/etc/ssl/certs/ca-certificates.crt`) — present on every distribution the slice targets.
 *    Nothing to do.
 *  - **macOS**: `libavformat.62.dylib` links `@loader_path/libgnutls.30.dylib` (verified by parsing
 *    the slice's Mach-O load commands). GnuTLS's default trust file is that same Linux path, which
 *    does not exist on macOS, and macOS has no GnuTLS-conventional store either. With zero trust
 *    anchors loaded, mpv's default-on `tls-verify` rejects EVERY certificate, so every HTTPS
 *    stream URL dies with MPV_ERROR_LOADING_FAILED — surfacing to the user as the generic
 *    "Time out, check internet connection (ERROR_UNKNOWN)" toast while Home and artwork (JVM TLS,
 *    which uses its own cacerts) work fine. That is exactly the macOS 2.3.6 playback failure.
 *
 * The fix is to point mpv's `tls-ca-file` at a CA bundle we ship ourselves. mpv maps the option to
 * ffmpeg's `ca_file` parameter of the `tls` protocol, which GnuTLS loads via
 * `gnutls_certificate_set_x509_trust_file` — a real trust store, verification stays ON.
 *
 * The bundle is Mozilla's CA list (curl.se/ca, MPL-2.0), vendored as a classpath resource beside
 * this class. mpv/ffmpeg can only open a real file path, so the resource is extracted once per
 * process into a temp file and reused for every handle created afterwards.
 */
internal object MpvTls {
    private const val TAG = "MpvTls"

    /** Classpath resource carrying the PEM bundle. */
    private const val RESOURCE_PATH = "/com/simpmusic/media_jvm/mpv/tls-ca-bundle.pem"

    /** Cached absolute path of the extracted bundle, or null until the first successful extract. */
    @Volatile
    private var extractedPath: Path? = null

    /**
     * Absolute path of a usable CA bundle file, or null when none is needed (not macOS) or none
     * could be provided. Callers must treat null as "leave mpv's defaults alone", not as a failure
     * worth blocking playback for.
     */
    fun bundledCaFile(): String? {
        if (!com.sun.jna.Platform.isMac()) return null
        extractedPath?.takeIf { Files.isRegularFile(it) }?.let { return it.toString() }
        synchronized(this) {
            // Re-check inside the lock: two handles created on different threads must extract once.
            extractedPath?.takeIf { Files.isRegularFile(it) }?.let { return it.toString() }
            return extract()
        }
    }

    private fun extract(): String? {
        // The staging file is created BEFORE the resource stream is opened, so a failure to create
        // it can never strand an open stream (review round 2, check 7). createTempFile gives the
        // file owner-only permissions on every platform (POSIX 600; Windows user-only ACL).
        val staging =
            try {
                Files.createTempFile("naudio-tls-ca-", ".pem.part")
            } catch (t: Throwable) {
                Logger.e(TAG, "Cannot create staging file for the TLS CA bundle", t)
                return null
            }
        // The final name is derived from the staging name (unique per attempt), and the copy lands
        // on the staging file first and is moved atomically into place afterwards: a partial write
        // can never exist at the path handed to mpv.
        val final = staging.resolveSibling(staging.fileName.toString().removeSuffix(".part"))
        return try {
            // The packaged app always carries the resource; a miss here means a broken build, not
            // a runtime condition. A missing stream is turned into an exception so the catch
            // below removes the staging file — this function has exactly one failure path.
            val resource =
                MpvTls::class.java.getResourceAsStream(RESOURCE_PATH)
                    ?: throw IllegalStateException("TLS CA bundle resource missing: $RESOURCE_PATH")
            resource.use { input -> Files.copy(input, staging, StandardCopyOption.REPLACE_EXISTING) }
            try {
                Files.move(staging, final, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(staging, final, StandardCopyOption.REPLACE_EXISTING)
            }
            final.toFile().deleteOnExit()
            Logger.d(TAG, "Extracted TLS CA bundle (${Files.size(final)} bytes) to $final")
            final.also { extractedPath = it }.toString()
        } catch (t: Throwable) {
            // The stream, the copy or the move failed: nothing is registered, and no partial
            // bundle is left behind. `deleteOnExit` was never reached, so the staging file must
            // go now; the final path cannot exist yet (names are unique per attempt), but the
            // defensive delete costs nothing.
            runCatching { Files.deleteIfExists(staging) }
            runCatching { Files.deleteIfExists(final) }
            Logger.e(TAG, "Failed to extract TLS CA bundle for mpv", t)
            null
        }
    }
}
