package `is`.xyz.mpv.assist

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * Bounded, dependency-free HTTPS bridge replacing curl subprocesses in jumpskip.lua.
 */
internal object HttpBridge {
    private const val MAX_RESPONSE_BYTES = 32 * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val DEFAULT_READ_TIMEOUT_MS = 20_000

    private val ALLOWED_HOSTS = setOf(
        "api.theintrodb.org",
        "api.introdb.app",
        "api.skipdb.tv",
        "api.aniskip.com",
        "api.themoviedb.org",
        "v3-cinemeta.strem.io",
        "graphql.anilist.co",
        "raw.githubusercontent.com",
        "api.opensubtitles.com",
        "rest.opensubtitles.org",
        "api.bsplayer-subtitles.com"
    )

    data class Response(
        val ok: Boolean,
        val statusCode: Int,
        val body: String,
        val error: String? = null
    )

    fun execute(
        method: String,
        urlString: String,
        headersJson: String?,
        body: String?,
        timeoutSec: Int = 20
    ): Response {
        val url = try {
            URL(urlString)
        } catch (e: Exception) {
            return Response(false, 0, "", "invalid url: ${e.message}")
        }

        if (url.protocol != "https" && url.protocol != "http") {
            return Response(false, 0, "", "unsupported scheme: ${url.protocol}")
        }
        val host = url.host.lowercase()
        if (host !in ALLOWED_HOSTS && !host.endsWith(".bsplayer-subtitles.com") && !host.endsWith(".opensubtitles.org") && !host.endsWith(".opensubtitles.com")) {
            return Response(false, 0, "", "host not permitted: $host")
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = method.uppercase()
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = (timeoutSec.coerceIn(2, 30)) * 1000
                instanceFollowRedirects = true
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("User-Agent", "mpv-android-lean/1.0")
            }

            if (!headersJson.isNullOrBlank()) {
                val hdrs = JSONObject(headersJson)
                val keys = hdrs.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = hdrs.optString(k, "")
                    if (k.isNotBlank() && v.isNotBlank()) {
                        conn.setRequestProperty(k, v)
                    }
                }
            }

            if (!body.isNullOrEmpty() && (conn.requestMethod == "POST" || conn.requestMethod == "PUT")) {
                conn.doOutput = true
                if (conn.getRequestProperty("Content-Type") == null) {
                    conn.setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { os ->
                    os.write(body.toByteArray(Charsets.UTF_8))
                }
            }

            val code = conn.responseCode
            val rawStream = if (code in 200..399) conn.inputStream else conn.errorStream
            val text = if (rawStream != null) {
                val stream: InputStream = if ("gzip".equals(conn.contentEncoding, ignoreCase = true)) {
                    GZIPInputStream(rawStream)
                } else {
                    rawStream
                }
                readBoundedUtf8(stream, MAX_RESPONSE_BYTES)
            } else {
                ""
            }
            Response(code in 200..299, code, text)
        } catch (e: Exception) {
            Response(false, 0, "", e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    fun readBoundedBytes(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0
        stream.use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                total += n
                if (total > limit) throw IllegalStateException("response exceeds $limit bytes")
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun readBoundedUtf8(stream: InputStream, limit: Int): String =
        String(readBoundedBytes(stream, limit), Charsets.UTF_8)
}
