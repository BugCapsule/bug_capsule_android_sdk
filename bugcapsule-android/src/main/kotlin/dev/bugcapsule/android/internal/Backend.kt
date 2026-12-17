package dev.bugcapsule.android.internal

import dev.bugcapsule.android.BugCapsuleBackendConfig
import dev.bugcapsule.android.core.J
import dev.bugcapsule.android.core.Json
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

enum class UploadStatus { UPLOADED, REJECTED, RETRY_LATER }

/** Result of one upload attempt. [retryAfterMs] comes from a `Retry-After` header; [httpStatus] is null without an HTTP answer. */
data class UploadResult(
    val status: UploadStatus,
    val serverId: String? = null,
    val message: String? = null,
    val retryAfterMs: Long? = null,
    val httpStatus: Int? = null,
) {
    /** The backend refused the credential (401/403): the remote config decides whether capture stops. */
    val unauthorized: Boolean get() = httpStatus == 401 || httpStatus == 403
}

sealed class ConfigFetchResult {
    data class Fetched(val config: RemoteCaptureConfig) : ConfigFetchResult()
    /**
     * [status] is null when there was no HTTP answer (offline, timeout).
     * [reason] / [detail] come from the backend's problem body, e.g.
     * `token_revoked` and what to do about it.
     */
    data class Failed(
        val message: String,
        val status: Int? = null,
        val retryAfterMs: Long? = null,
        val reason: String? = null,
        val detail: String? = null,
    ) : ConfigFetchResult() {
        /** The ingest credential was refused (revoked, expired, rotated, unknown). */
        val unauthorized: Boolean get() = status == 401 || status == 403

        /** No answer, or one worth retrying: the backend is unreachable for now. */
        val unreachable: Boolean get() = status == null || status >= 500 || status == 408 || status == 429
    }
}

/** How the SDK talks to the backend; tests substitute a fake. */
interface Transport {
    fun fetchConfig(): ConfigFetchResult
    fun admission(id: String): UploadResult? = null
    fun upload(bytes: ByteArray): UploadResult

    /**
     * `POST /v1/envelope` with a gzip-compressed envelope (monitoring-v1 §1).
     * Items the server rejects in a `200` are never retried, so `200` is
     * [UploadStatus.UPLOADED] whatever it says about single items.
     */
    fun sendEnvelope(gzippedJson: ByteArray): UploadResult =
        UploadResult(UploadStatus.REJECTED, message = "envelopes are not supported by this transport")
}

/**
 * `GET /v1/sdk/config`, `POST /v1/capsules` and `POST /v1/envelope` over [HttpURLConnection] (the
 * SDK's own traffic never goes through the app's OkHttp client, so it is not
 * captured or replayed).
 */
internal class BackendClient(
    private val config: BugCapsuleBackendConfig,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : Transport {
    private fun url(path: String) = URL(config.url.trimEnd('/') + path)

    override fun fetchConfig(): ConfigFetchResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (url("/v1/sdk/config").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 20_000
                setRequestProperty("Authorization", "Bearer ${config.ingestKey}")
                setRequestProperty("Accept", "application/json")
            }
            val status = conn.responseCode
            val body = readBody(conn)
            if (status != 200) {
                val problem = try {
                    J.obj(Json.parse(body))
                } catch (_: Exception) {
                    null
                }
                return ConfigFetchResult.Failed(
                    "HTTP $status",
                    status,
                    retryAfter(conn),
                    reason = J.str(problem?.get("reason"))?.take(100),
                    detail = J.str(problem?.get("detail"))?.take(500),
                )
            }
            val json = J.obj(Json.parse(body)) ?: return ConfigFetchResult.Failed("config is not a JSON object")
            ConfigFetchResult.Fetched(RemoteCaptureConfig.fromJson(json, fetchedAtMs = nowMs()))
        } catch (e: Exception) {
            ConfigFetchResult.Failed(e.toString())
        } finally {
            conn?.disconnect()
        }
    }

    override fun admission(id: String): UploadResult? {
        val body = Json.stringify(mapOf("capsuleId" to id)).toByteArray(Charsets.UTF_8)
        val decision = post("/v1/capture-admission", body, "application/json", gzipEncoded = false) { json ->
            UploadResult(UploadStatus.UPLOADED, serverId = J.str(json?.get("action")))
        }
        return when (decision.serverId) {
            "skip" -> UploadResult(UploadStatus.UPLOADED, message = "scenario_covered")
            "retry" -> UploadResult(UploadStatus.RETRY_LATER, message = "scenario_reserved")
            else -> null
        }
    }

    override fun upload(bytes: ByteArray): UploadResult =
        post("/v1/capsules", bytes, "application/octet-stream", gzipEncoded = false) { json ->
            UploadResult(UploadStatus.UPLOADED, serverId = J.str(json?.get("id")))
        }

    override fun sendEnvelope(gzippedJson: ByteArray): UploadResult =
        post("/v1/envelope", gzippedJson, "application/json", gzipEncoded = true) { json ->
            val rejected = J.list(json?.get("rejected")) ?: emptyList()
            if (rejected.isNotEmpty()) {
                SdkLog.w("envelope items rejected: " + rejected.take(5).joinToString { J.str(J.obj(it)?.get("reason")) ?: "?" })
            }
            UploadResult(UploadStatus.UPLOADED, message = if (rejected.isEmpty()) null else "${rejected.size} items rejected")
        }

    private fun post(
        path: String,
        bytes: ByteArray,
        contentType: String,
        gzipEncoded: Boolean,
        onSuccess: (Map<String, Any?>?) -> UploadResult,
    ): UploadResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (url(path).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                // Room for a slow uplink: 20 s plus 1 s per 16 KB.
                readTimeout = 20_000 + (bytes.size / (16 * 1024)) * 1000
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(bytes.size)
                setRequestProperty("Authorization", "Bearer ${config.ingestKey}")
                setRequestProperty("Content-Type", contentType)
                if (gzipEncoded) setRequestProperty("Content-Encoding", "gzip")
            }
            conn.outputStream.use { it.write(bytes) }
            val status = conn.responseCode
            val json = try {
                J.obj(Json.parse(readBody(conn)))
            } catch (_: Exception) {
                null
            }
            if (status == 200 || status == 201 || status == 202) return onSuccess(json)
            val code = J.str(json?.get("code")) ?: "HTTP $status"
            // 4xx other than 401/408/429 never succeed: drop instead of retrying.
            val retry = status >= 500 || status == 401 || status == 408 || status == 429
            UploadResult(
                if (retry) UploadStatus.RETRY_LATER else UploadStatus.REJECTED,
                message = code,
                retryAfterMs = retryAfter(conn),
                httpStatus = status,
            )
        } catch (e: Exception) {
            UploadResult(UploadStatus.RETRY_LATER, message = e.toString())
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
                if (total > 1024 * 1024) break
                out.write(buf, 0, n)
            }
            String(out.toByteArray(), Charsets.UTF_8)
        }
    }

    private fun retryAfter(conn: HttpURLConnection): Long? =
        conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(0, 86_400)?.times(1000)
}
