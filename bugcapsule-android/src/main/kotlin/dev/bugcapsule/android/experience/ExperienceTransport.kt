package dev.bugcapsule.android.experience

import dev.bugcapsule.android.BugCapsuleBackendConfig
import dev.bugcapsule.android.core.J
import dev.bugcapsule.android.core.Json
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPOutputStream

/**
 * How an upload ended (contract §2, same classes as the web SDK):
 * [Ok] stored (response JSON passed on); [Rejected] final 4xx (400, 409
 * `chunk_conflict`, 413, 422, 507): never retried; [Disabled] 403
 * `capture_disabled`: stop and purge; [Unsupported] 404: this backend has no
 * Experience Analytics; [Retry] network error, 401/408/429/5xx, 409
 * `session_unknown`: keep and back off.
 */
internal sealed class EaSendResult {
    data class Ok(val json: Map<String, Any?>?) : EaSendResult()
    data class Rejected(val code: String) : EaSendResult()
    data class Disabled(val code: String) : EaSendResult()
    data class Unsupported(val code: String) : EaSendResult()
    data class Retry(val code: String, val retryAfterMs: Long? = null) : EaSendResult()

    companion object {
        private const val MAX_RETRY_AFTER_MS = 86_400_000L
        private val DELAY_SECONDS = Regex("^[0-9]+$")
        private val HTTP_DATES = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz", // IMF-fixdate (RFC 9110)
            "EEEE, dd-MMM-yy HH:mm:ss zzz", // RFC 850
            "EEE MMM d HH:mm:ss yyyy", // asctime
        )

        /**
         * `Retry-After` (RFC 9110 §10.2.3) in ms: delay-seconds or an
         * HTTP-date, capped at one day; a date in the past means retry now
         * (0). Null when absent or unreadable (the backoff applies).
         */
        fun retryAfterMs(raw: String?, nowMs: Long = System.currentTimeMillis()): Long? {
            val v = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (DELAY_SECONDS.matches(v)) {
                val secs = v.toBigInteger()
                return if (secs > java.math.BigInteger.valueOf(MAX_RETRY_AFTER_MS / 1000)) MAX_RETRY_AFTER_MS else secs.toLong() * 1000
            }
            val text = v.replace(Regex("\\s+"), " ") // asctime pads the day with a space
            for (pattern in HTTP_DATES) {
                val f = java.text.SimpleDateFormat(pattern, java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("GMT")
                    isLenient = false
                }
                val pos = java.text.ParsePosition(0)
                val date = f.parse(text, pos) ?: continue
                if (pos.index != text.length) continue
                return (date.time - nowMs).coerceIn(0, MAX_RETRY_AFTER_MS)
            }
            return null
        }

        fun classify(status: Int, json: Map<String, Any?>?, retryAfterMs: Long?): EaSendResult {
            if (status in 200..299) return Ok(json)
            val code = J.str(json?.get("code")) ?: J.str(json?.get("reason")) ?: "HTTP $status"
            if (status == 403) return Disabled(code)
            if (status == 404) return Unsupported(code)
            // 507: the project's recording storage is used up; retrying cannot help.
            if (status == 507) return Rejected("quota_exceeded")
            val sessionUnknown = status == 409 && J.str(json?.get("reason")) == "session_unknown"
            if (sessionUnknown || status >= 500 || status == 401 || status == 408 || status == 429) {
                return Retry(if (sessionUnknown) "session_unknown" else code, retryAfterMs ?: if (sessionUnknown) 30_000L else null)
            }
            return Rejected(code)
        }
    }
}

/** `POST /v1/experience/batch` and `/v1/experience/recording`; tests substitute a fake. */
internal interface ExperienceTransport {
    /** [json]: the batch document (gzip-compressed on the wire when over 1 KiB). */
    fun sendBatch(json: ByteArray): EaSendResult

    /** [gzipped]: a gzip JSON chunk (contract §8). */
    fun sendChunk(gzipped: ByteArray): EaSendResult
}

internal object Gzip {
    fun compress(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(bytes.size / 4 + 64)
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }
}

/**
 * Over [HttpURLConnection] with the project's ingest credential, like the
 * SDK's other traffic (never through the app's HTTP client, so it is not
 * captured or replayed). No cookies, no device identifiers in headers.
 */
internal class HttpExperienceTransport(private val backend: BugCapsuleBackendConfig) : ExperienceTransport {
    override fun sendBatch(json: ByteArray): EaSendResult =
        if (json.size > 1024) post("/v1/experience/batch", Gzip.compress(json), gzip = true) else post("/v1/experience/batch", json, gzip = false)

    override fun sendChunk(gzipped: ByteArray): EaSendResult = post("/v1/experience/recording", gzipped, gzip = true)

    private fun post(path: String, body: ByteArray, gzip: Boolean): EaSendResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(backend.url.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 20_000 + (body.size / (16 * 1024)) * 1000
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                setFixedLengthStreamingMode(body.size)
                setRequestProperty("Authorization", "Bearer ${backend.ingestKey}")
                setRequestProperty("Content-Type", "application/json")
                if (gzip) setRequestProperty("Content-Encoding", "gzip")
            }
            conn.outputStream.use { it.write(body) }
            val status = conn.responseCode
            val json = try {
                J.obj(Json.parse(readBody(conn)))
            } catch (_: Exception) {
                null
            }
            val retryAfter = EaSendResult.retryAfterMs(conn.getHeaderField("Retry-After"))
            EaSendResult.classify(status, json, retryAfter)
        } catch (e: Exception) {
            EaSendResult.Retry(e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream: InputStream? = try {
            conn.inputStream
        } catch (_: Exception) {
            conn.errorStream
        }
        stream ?: return ""
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > 256 * 1024) break
                out.write(buf, 0, n)
            }
            String(out.toByteArray(), Charsets.UTF_8)
        }
    }
}
