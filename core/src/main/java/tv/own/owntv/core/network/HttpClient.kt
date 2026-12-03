package tv.own.owntv.core.network

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Thin OkHttp wrapper for fetching M3U playlists and Xtream JSON. [get] streams the response body to
 * a block (so huge payloads are never fully buffered) and always closes the response. A per-source
 * custom User-Agent can be supplied.
 */
class HttpClient(private val client: OkHttpClient) {

    /** Non-2xx response. Thrown before the body block runs, so retrying it never re-emits parsed items. */
    class HttpStatusException(val code: Int, message: String) : IOException(message)

    /**
     * Same pool, dispatcher, proxy and DNS as [client], but with OkHttp's connection-failure recovery on.
     * A server that closed a kept-alive socket while it sat in the pool fails the next GET on it at once;
     * this client retries such a request on a fresh connection, before any response, with no delay.
     */
    private val retryingClient: OkHttpClient by lazy { client.newBuilder().retryOnConnectionFailure(true).build() }

    /**
     * [retryOnConnectionFailure]: let OkHttp retry a request whose connection failed before a response
     * came back (a stale pooled socket, another route of the host). For small idempotent API calls that
     * are often the first request in minutes; long downloads keep the shared client's setting.
     */
    suspend fun <T> get(
        url: String,
        userAgent: String? = null,
        onProgress: ((Long, Long?) -> Unit)? = null,
        maxAttempts: Int = 1,
        headers: Map<String, String> = emptyMap(),
        retryOnConnectionFailure: Boolean = false,
        block: suspend (InputStream) -> T,
    ): T = withContext(Dispatchers.IO) {
        val ua = userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            // Caller-supplied identity headers (today: the metadata Worker's x-owntv-key / x-owntv-client).
            // Blank values are dropped so an unconfigured build never sends an empty header.
            .apply { headers.forEach { (name, value) -> if (value.isNotBlank()) header(name, value) } }
            .build()

        val coroutineContext = currentCoroutineContext()
        val startedAt = SystemClock.elapsedRealtime()
        val safeUrl = redactUrl(url)
        val attempts = maxAttempts.coerceAtLeast(1)
        var attempt = 1
        while (attempt <= attempts) {
            coroutineContext.ensureActive()
            val call = (if (retryOnConnectionFailure) retryingClient else client).newCall(request)
            val cancellationHook = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) call.cancel()
            }
            var responseReceived = false
            Log.d(TAG, "GET start url=$safeUrl ua=${ua.take(48)} attempt=$attempt/$attempts")
            try {
                call.execute().use { response ->
                    responseReceived = true
                    val headersAt = SystemClock.elapsedRealtime()
                    if (!response.isSuccessful) throw HttpStatusException(response.code, "HTTP ${response.code} for ${redactUrl(url)}")
                    val body = response.body
                    val totalBytes = body.contentLength().takeIf { it >= 0 }
                    // Info, not debug, and deliberately so: release builds strip Log.d, and this one
                    // line is what answers "are we actually getting gzip?" — the question behind a
                    // 73 MB catalogue body that the provider drops four minutes in. It
                    // was debug-level for exactly as long as that question went unanswered.
                    Log.i(
                        TAG,
                        "GET headers url=$safeUrl code=${response.code} contentLength=${totalBytes ?: -1} " +
                            "contentEncoding=${response.header("Content-Encoding").orEmpty()} " +
                            // The one that actually answers the question. OkHttp adds
                            // `Accept-Encoding: gzip` on its own when the caller sets none, and then
                            // *strips* Content-Encoding from the user-facing response after
                            // decompressing — so the field above reads empty whether gzip happened
                            // or not. The network response still carries the wire value.
                            "wireEncoding=${response.networkResponse?.header("Content-Encoding").orEmpty()} " +
                            "transferEncoding=${response.header("Transfer-Encoding").orEmpty()} " +
                            "headersMs=${headersAt - startedAt}",
                    )
                    onProgress?.invoke(0, totalBytes)
                    body.byteStream().withProgress(totalBytes, onProgress, safeUrl).use { input ->
                        return@withContext block(input).also {
                            Log.d(TAG, "GET body done url=$safeUrl totalMs=${SystemClock.elapsedRealtime() - startedAt}")
                        }
                    }
                }
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                // Retry only when the body block never ran: no response at all, or a 5xx/429 status
                // (thrown before the block). Mid-body failures are NOT retried — the block may already
                // have consumed items, and the truncation fallback handles those.
                val retryableStatus = e is HttpStatusException && (e.code in 500..599 || e.code == 429)
                val retrying = (!responseReceived || retryableStatus) && attempt < attempts
                Log.w(
                    TAG,
                    "GET failed url=$safeUrl attempt=$attempt/$attempts totalMs=${SystemClock.elapsedRealtime() - startedAt} " +
                        "message=${e.message}${if (retrying) " retrying" else ""}",
                    e,
                )
                if (!retrying) throw e
            } finally {
                cancellationHook?.dispose()
            }
            delay((RETRY_DELAY_MS * attempt).coerceAtMost(MAX_RETRY_DELAY_MS))
            attempt++
        }
        throw IOException("GET failed for $safeUrl")
    }

    /** Convenience for small responses (e.g. Xtream category lists). */
    suspend fun getText(
        url: String,
        userAgent: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): String = get(url, userAgent, headers = headers) { it.readBytes().decodeToString() }

    companion object {
        private const val TAG = "HttpClient"

        /** Player-style UA that IPTV panels broadly accept. Overridable per source. */
        const val DEFAULT_USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"

        /**
         * The identity to fall back on when a provider refuses [DEFAULT_USER_AGENT] outright.
         *
         * Some hosts sit behind a WAF that blocklists player User-Agents by name: measured on a
         * Cloudflare-fronted panel that answers `VLC/3.0.20 LibVLC/3.0.20` — and `vlc`, and `okhttp/…`,
         * and a blank UA — with a 403 "Just a moment…" challenge page, while serving the identical URL
         * 200 to anything else. A bare `Mozilla/5.0` was enough to clear that particular panel, but the
         * full desktop-browser string is what such rules are actually written around, so it is the safer
         * bet against the next WAF that scores UA *completeness* rather than matching a blocklist.
         *
         * Never the default — plenty of panels expect (and some require) the VLC identity, so this is
         * only ever reached after the default has actually been refused.
         */
        const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
        private const val RETRY_DELAY_MS = 750L
        private const val MAX_RETRY_DELAY_MS = 3_000L

        /** Mask credentials for display (info overlay / logs): query params AND Xtream `/type/user/pass/`
         *  and `/user/pass/{id}` path segments, which is where live URLs embed them. Safe on free text
         *  (an error message with a URL in it), not just on a bare URL. */
        private val relayAddress = Regex("""http://127[.]0[.]0[.]1:[0-9]+/[a-f0-9-]{36}""")
        fun redactUrl(url: String): String = url
            .replace(relayAddress, "loopback")
            .replace(QUERY_CREDENTIALS, "$1=***")
            .replace(PATH_CREDENTIALS, "$1•••/•••/")
            // The short form an Xtream `get.php` playlist uses for live channels: `host/user/pass/{id}`,
            // no type segment. A numeric last segment right after two others is that shape; the odd
            // non-Xtream path of the same shape loses two segments of a log line, never a secret.
            .replace(SHORT_XTREAM_PATH, "$1•••/•••/$2")
            .replace(USERINFO, "$1***@")

        // Compiled once: redactUrl runs on every logged HTTP response and every play() line, several times
        // a second while a live channel plays with detailed logging on.
        // `mac` is a Stalker portal's credential (`…/play/live.php?mac=…`).
        private val QUERY_CREDENTIALS = Regex("(?i)(username|password|user|pass|token|data|auth|signature|sig|key|mac)=[^&]*")
        // `timeshift` is the catch-up/archive form (/timeshift/user/pass/duration/start/id.ts) — it embeds
        // the same credentials as a live URL, so it must be masked here too.
        private val PATH_CREDENTIALS = Regex("(?i)(://[^/]+/(?:live|movie|series|vod|timeshift)/)([^/]+)/([^/]+)/")
        // Userinfo credentials in a `scheme://user:pass@host` URL (e.g. a proxy URL handed to mpv, or any
        // source URL with embedded creds).
        private val USERINFO = Regex("(?i)(://)([^/@:]+)(:[^/@]*)?@")

        /** Mask a bare hostname for display (logs, errors), as [redactUrl] masks a URL's credentials: the
         *  provider's host identifies the account's panel as surely as the credentials do. */
        fun redactHost(hostname: String): String = "•••"

        private val SHORT_XTREAM_PATH =
            Regex("(://[^/\\s]+/)[^/\\s?#]+/[^/\\s?#]+/(\\d+(?:\\.[A-Za-z0-9]+)?)(?=$|[?#:\\s\"'),;\\]>])")
    }
}

internal fun InputStream.withProgress(
    totalBytes: Long?,
    onProgress: ((Long, Long?) -> Unit)?,
    diagnosticLabel: String? = null,
): InputStream = if (onProgress == null && diagnosticLabel == null) {
    this
} else {
    ProgressInputStream(this, totalBytes, onProgress, diagnosticLabel)
}

private class ProgressInputStream(
    input: InputStream,
    private val totalBytes: Long?,
    private val onProgress: ((Long, Long?) -> Unit)?,
    private val diagnosticLabel: String?,
) : FilterInputStream(input) {
    private val startedAt = SystemClock.elapsedRealtime()
    private var bytesRead = 0L
    private var lastNotifiedBytes = 0L
    private var lastNotifiedAt = 0L
    private var lastDiagnosticBytes = 0L
    private var lastDiagnosticAt = startedAt
    private var readCalls = 0L
    private var readBlockedMs = 0L
    private var maxReadMs = 0L

    // No per-call timing here: a caller reading byte-by-byte would pay two clock syscalls per byte.
    override fun read(): Int {
        val value = super.read()
        if (value >= 0) advance(1)
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val started = SystemClock.elapsedRealtime()
        val read = super.read(b, off, len)
        recordRead(SystemClock.elapsedRealtime() - started)
        if (read > 0) advance(read.toLong())
        return read
    }

    override fun close() {
        try {
            super.close()
        } finally {
            notifyProgress(force = true)
        }
    }

    private fun recordRead(durationMs: Long) {
        readCalls++
        readBlockedMs += durationMs
        if (durationMs > maxReadMs) maxReadMs = durationMs
    }

    private fun advance(delta: Long) {
        bytesRead += delta
        notifyProgress()
    }

    private fun notifyProgress(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime() // monotonic — wall clock can jump on NTP sync
        val bytesDelta = bytesRead - lastNotifiedBytes
        val timeDelta = now - lastNotifiedAt
        val complete = totalBytes?.let { bytesRead >= it } == true
        if (!force && bytesDelta < PROGRESS_BYTES_STEP && timeDelta < PROGRESS_MIN_INTERVAL_MS && !complete) return
        lastNotifiedBytes = bytesRead
        lastNotifiedAt = now
        onProgress?.invoke(bytesRead, totalBytes)
        notifyDiagnostics(force)
    }

    private fun notifyDiagnostics(force: Boolean = false) {
        val label = diagnosticLabel ?: return
        val now = SystemClock.elapsedRealtime()
        val bytesDelta = bytesRead - lastDiagnosticBytes
        val timeDelta = now - lastDiagnosticAt
        if (!force && bytesDelta < DIAGNOSTIC_BYTES_STEP && timeDelta < DIAGNOSTIC_MIN_INTERVAL_MS) return
        val kbps = if (timeDelta > 0) bytesDelta * 1000 / timeDelta / 1024 else 0
        Log.d(
            "HttpClient",
            "GET body progress url=$label bytes=$bytesRead total=${totalBytes ?: -1} " +
                "deltaBytes=$bytesDelta deltaMs=$timeDelta kbps=$kbps " +
                "readCalls=$readCalls readBlockedMs=$readBlockedMs maxReadMs=$maxReadMs " +
                "elapsedMs=${now - startedAt}",
        )
        lastDiagnosticBytes = bytesRead
        lastDiagnosticAt = now
    }

    private companion object {
        const val PROGRESS_BYTES_STEP = 256L * 1024L
        const val PROGRESS_MIN_INTERVAL_MS = 150L
        const val DIAGNOSTIC_BYTES_STEP = 2L * 1024L * 1024L
        const val DIAGNOSTIC_MIN_INTERVAL_MS = 5_000L
    }
}
