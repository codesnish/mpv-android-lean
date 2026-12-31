package `is`.xyz.mpv.assist

import android.content.Context
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

/**
 * Exact native port of desktop tools/autosub_synced.py.
 * Supports OpenSubtitles movie hashing, timing reference verification against embedded tracks,
 * bilingual CJK stripping, and verified subtitle caching.
 */
internal object SubSyncEngine {
    private val CJK_RE = Regex("""[\u3040-\u30ff\u4e00-\u9fff\uac00-\ud7af]""")
    private val SRT_TIME_RE = Regex("""(\d+):(\d+):(\d+)[,.](\d+)\s*-->""")
    private val ASS_TIME_RE = Regex("""^Dialogue:\s*\d+,(\d+):(\d+):(\d+)\.(\d+),""", RegexOption.MULTILINE)

    data class Config(
        val language: String = "en",
        val osUsername: String = "",
        val osPassword: String = "",
        val osApiKey: String = ""
    )

    data class Candidate(
        val provider: String,
        val id: String,
        val fileId: Long?,
        val downloadUrl: String?,
        val isHashMatch: Boolean,
        val hearingImpaired: Boolean,
        val matchScore: Int
    )

    data class SyncScore(
        val synced: Boolean,
        val medianError: Double,
        val within1sRatio: Double
    )

    data class Result(val status: String, val payload: String = "")

    fun loadConfig(configDir: File): Config {
        var lang = "en"
        var user = ""
        var pass = ""
        var apiKey = ""
        val cfgFile = File(configDir, "autosub-synced.conf")
        if (cfgFile.isFile) {
            try {
                cfgFile.forEachLine(Charsets.UTF_8) { raw ->
                    val line = raw.substringBefore('#').trim()
                    val eq = line.indexOf('=')
                    if (eq > 0) {
                        val k = line.substring(0, eq).trim()
                        val v = line.substring(eq + 1).trim()
                        when (k) {
                            "language" -> if (v.isNotEmpty()) lang = v
                            "opensubtitles_username" -> user = v
                            "opensubtitles_password" -> pass = v
                            "opensubtitles_api_key" -> apiKey = v
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return Config(lang, user, pass, apiKey)
    }

    /**
     * Standard OpenSubtitles 64-bit movie hash (file size + sum of first & last 64 KiB LE uint64s).
     */
    fun computeOpenSubtitlesHash(file: File): String? {
        val size = file.length()
        if (size < 65536L) return null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                var hash = size
                val chunk = ByteArray(65536)
                raf.seek(0)
                raf.readFully(chunk)
                hash += sumLittleEndianLongs(chunk)
                raf.seek(size - 65536L)
                raf.readFully(chunk)
                hash += sumLittleEndianLongs(chunk)
                "%016x".format(hash)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sumLittleEndianLongs(buf: ByteArray): Long {
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        var sum = 0L
        val count = buf.size / 8
        for (i in 0 until count) {
            sum += bb.long
        }
        return sum
    }

    fun parseSubCues(text: String): DoubleArray {
        val set = HashSet<Double>()
        for (m in SRT_TIME_RE.findAll(text)) {
            val fracStr = m.groupValues[4]
            val frac = fracStr.toInt() / 10.0.pow(fracStr.length)
            set.add(m.groupValues[1].toInt() * 3600.0 + m.groupValues[2].toInt() * 60.0 + m.groupValues[3].toInt() + frac)
        }
        if (set.isEmpty()) {
            for (m in ASS_TIME_RE.findAll(text)) {
                val fracStr = m.groupValues[4]
                val frac = fracStr.toInt() / 10.0.pow(fracStr.length)
                set.add(m.groupValues[1].toInt() * 3600.0 + m.groupValues[2].toInt() * 60.0 + m.groupValues[3].toInt() + frac)
            }
        }
        val arr = set.toDoubleArray()
        arr.sort()
        return arr
    }

    private fun nearestDistances(src: DoubleArray, dst: DoubleArray): DoubleArray {
        val dists = DoubleArray(src.size)
        val n = dst.size
        for (k in src.indices) {
            val x = src[k]
            var idx = dst.binarySearch(x)
            if (idx < 0) idx = -(idx + 1)
            var best = 999.0
            if (idx < n) best = min(best, abs(dst[idx] - x))
            if (idx > 0) best = min(best, abs(dst[idx - 1] - x))
            dists[k] = best
        }
        return dists
    }

    private fun median(values: DoubleArray): Double {
        if (values.isEmpty()) return 999.0
        val copy = values.copyOf()
        copy.sort()
        val mid = copy.size / 2
        return if (copy.size % 2 == 1) copy[mid] else (copy[mid - 1] + copy[mid]) / 2.0
    }

    /**
     * Exact port of autosub_synced.py:score_against_reference().
     */
    fun scoreAgainstReference(cues: DoubleArray, refWindows: Array<DoubleArray>): SyncScore {
        if (cues.size < 20 || refWindows.isEmpty()) {
            return SyncScore(false, 999.0, 0.0)
        }
        val allDists = ArrayList<Double>()
        var goodWindows = 0

        for (ref in refWindows) {
            if (ref.isEmpty()) continue
            val dRef = nearestDistances(ref, cues)
            val medRef = median(dRef)
            var chosen = dRef

            val lo = ref.first() - 1.0
            val hi = ref.last() + 1.0
            val subInWin = cues.filter { it in lo..hi }.toDoubleArray()
            if (subInWin.size >= maxOf(3, ref.size / 2)) {
                val dSub = nearestDistances(subInWin, ref)
                if (median(dSub) < medRef) {
                    chosen = dSub
                }
            }

            val winWithin1s = chosen.count { it <= 1.0 }.toDouble() / chosen.size
            val winMed = median(chosen)
            if (winWithin1s >= 0.65 && winMed <= 0.65) {
                goodWindows++
            }
            for (d in chosen) allDists.add(d)
        }

        if (allDists.isEmpty()) return SyncScore(false, 999.0, 0.0)
        val allArr = allDists.toDoubleArray()
        val overallMed = median(allArr)
        val overallWithin1s = allArr.count { it <= 1.0 }.toDouble() / allArr.size
        val goodRatio = goodWindows.toDouble() / refWindows.size
        val synced = overallWithin1s >= 0.75 && overallMed <= 0.45 && goodRatio >= 0.75
        return SyncScore(synced, overallMed, overallWithin1s)
    }

    fun stripCjk(text: String): String =
        text.lineSequence().filterNot { CJK_RE.containsMatchIn(it) }.joinToString("\n")

    fun verifyExisting(
        context: Context,
        configDir: File,
        cache: AssistCache,
        videoPath: String,
        langArg: String?,
        existingSubPath: String,
        jobId: Long,
        isCancelled: () -> Boolean
    ): Result {
        val cfg = loadConfig(configDir)
        val lang = if (!langArg.isNullOrBlank()) langArg else cfg.language
        val refWindows = extractReferenceWindows(videoPath, lang, jobId)
        if (isCancelled()) return Result("CANCELLED")

        val subFile = File(existingSubPath)
        if (refWindows.isEmpty()) {
            if (subFile.isFile) {
                cache.recordVerifiedSub(subFile.absolutePath, subFile.length(), subFile.lastModified() / 1000L)
            }
            return Result("VALID")
        }

        val text = try {
            subFile.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
        val score = scoreAgainstReference(parseSubCues(text), refWindows)
        if (score.synced) {
            if (subFile.isFile) {
                cache.recordVerifiedSub(subFile.absolutePath, subFile.length(), subFile.lastModified() / 1000L)
            }
            return Result("VALID")
        }

        val replacement = findAndSaveSubtitle(videoPath, lang, cfg, refWindows, cache, isCancelled)
            ?: return Result("UNSYNCED")
        return Result("REPLACED", replacement)
    }

    fun download(
        context: Context,
        configDir: File,
        cache: AssistCache,
        videoPath: String,
        langArg: String?,
        jobId: Long,
        isCancelled: () -> Boolean
    ): Result {
        val cfg = loadConfig(configDir)
        val lang = if (!langArg.isNullOrBlank()) langArg else cfg.language
        val refWindows = extractReferenceWindows(videoPath, lang, jobId)
        if (isCancelled()) return Result("CANCELLED")

        val saved = findAndSaveSubtitle(videoPath, lang, cfg, refWindows, cache, isCancelled)
            ?: return Result("NONE")
        return Result("OK", saved)
    }

    private fun extractReferenceWindows(videoPath: String, lang: String, jobId: Long): Array<DoubleArray> {
        val f = File(videoPath)
        if (!f.isFile || !f.canRead()) return emptyArray()
        val codes = expandLangCodes(lang)
        return try {
            ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                NativeMediaAssist.nativeExtractSubReferenceWindows(pfd.fd, codes, jobId) ?: emptyArray()
            }
        } catch (_: Exception) {
            emptyArray()
        }
    }

    private fun expandLangCodes(lang: String): Array<String> {
        val l = lang.lowercase()
        return when (l) {
            "en", "eng" -> arrayOf("en", "eng")
            "ja", "jpn", "jp" -> arrayOf("ja", "jpn", "jp")
            "zh", "zho", "chi" -> arrayOf("zh", "zho", "chi")
            "ko", "kor" -> arrayOf("ko", "kor")
            else -> arrayOf(l)
        }
    }

    private fun findAndSaveSubtitle(
        videoPath: String,
        lang: String,
        cfg: Config,
        refWindows: Array<DoubleArray>,
        cache: AssistCache,
        isCancelled: () -> Boolean
    ): String? {
        val videoFile = File(videoPath)
        if (!videoFile.isFile || !videoFile.canRead()) return null
        val movieHash = computeOpenSubtitlesHash(videoFile)
        val hasRef = refWindows.isNotEmpty()
        val foreignWanted = lang.lowercase() in setOf("zh", "zho", "ja", "jpn", "ko", "kor")

        var bestCleanMed = Double.MAX_VALUE
        var bestCleanText: String? = null
        var bestBilingualMed = Double.MAX_VALUE
        var bestBilingualText: String? = null

        val candidates = mutableListOf<Candidate>()
        // 1) OpenSubtitles.com REST API v1 (when API key / credentials configured)
        if (cfg.osApiKey.isNotBlank() && !isCancelled()) {
            candidates.addAll(searchOpenSubtitlesCom(videoFile, movieHash, lang, cfg))
        }
        // 2) OpenSubtitles legacy REST (hash + filename)
        if (!isCancelled()) {
            candidates.addAll(searchOpenSubtitlesOrg(videoFile, movieHash, lang))
        }

        val hashed = candidates.filter { it.isHashMatch }
            .sortedBy { it.hearingImpaired }
            .take(5)
        val nonHashed = if (hasRef) {
            candidates.filterNot { it.isHashMatch }
                .sortedWith(compareByDescending<Candidate> { it.matchScore }.thenBy { it.hearingImpaired })
                .take(8)
        } else {
            emptyList()
        }

        val batches = listOf(hashed, nonHashed)
        outer@ for (batch in batches) {
            for (cand in batch) {
                if (isCancelled()) return null
                val rawText = downloadCandidate(cand, cfg) ?: continue
                val isBilingual = !foreignWanted && CJK_RE.containsMatchIn(rawText)
                val med = if (hasRef) {
                    val score = scoreAgainstReference(parseSubCues(rawText), refWindows)
                    if (!score.synced) continue
                    score.medianError
                } else {
                    0.0
                }

                if (isBilingual) {
                    if (med < bestBilingualMed) {
                        bestBilingualMed = med
                        bestBilingualText = rawText
                    }
                    continue
                }
                if (med < bestCleanMed) {
                    bestCleanMed = med
                    bestCleanText = rawText
                }
                if (!hasRef || bestCleanMed <= 0.25) break@outer
            }
        }

        val finalText = bestCleanText ?: bestBilingualText?.let { stripCjk(it) } ?: return null
        val baseName = videoFile.nameWithoutExtension
        val subName = "$baseName.$lang.srt"
        val target = File(videoFile.parentFile, subName)
        val savedFile = try {
            target.writeText(finalText, Charsets.UTF_8)
            target
        } catch (_: Exception) {
            val fallback = File(cache.savedSubsDirectory(), subName)
            fallback.writeText(finalText, Charsets.UTF_8)
            fallback
        }

        cache.recordVerifiedSub(savedFile.absolutePath, savedFile.length(), savedFile.lastModified() / 1000L)
        return savedFile.absolutePath
    }

    private fun searchOpenSubtitlesCom(
        videoFile: File,
        movieHash: String?,
        lang: String,
        cfg: Config
    ): List<Candidate> {
        val params = mutableListOf("languages=${URLEncoder.encode(lang, "UTF-8")}")
        if (!movieHash.isNullOrBlank()) params.add("moviehash=$movieHash")
        params.add("query=${URLEncoder.encode(videoFile.nameWithoutExtension, "UTF-8")}")
        val url = "https://api.opensubtitles.com/api/v1/subtitles?${params.joinToString("&")}"
        val headers = JSONObject()
            .put("Api-Key", cfg.osApiKey)
            .put("Accept", "application/json")
            .toString()
        val resp = HttpBridge.execute("GET", url, headers, null, 15)
        if (!resp.ok) return emptyList()

        val out = mutableListOf<Candidate>()
        val data = try {
            JSONObject(resp.body).optJSONArray("data")
        } catch (_: Exception) {
            null
        } ?: return out

        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val attrs = item.optJSONObject("attributes") ?: continue
            val files = attrs.optJSONArray("files") ?: continue
            val fileObj = files.optJSONObject(0) ?: continue
            val fileId = fileObj.optLong("file_id", -1L)
            if (fileId <= 0L) continue
            out.add(
                Candidate(
                    provider = "opensubtitlescom",
                    id = item.optString("id"),
                    fileId = fileId,
                    downloadUrl = null,
                    isHashMatch = attrs.optBoolean("moviehash_match", false),
                    hearingImpaired = attrs.optBoolean("hearing_impaired", false),
                    matchScore = if (attrs.optBoolean("moviehash_match", false)) 100 else 50
                )
            )
        }
        return out
    }

    private fun searchOpenSubtitlesOrg(
        videoFile: File,
        movieHash: String?,
        lang: String
    ): List<Candidate> {
        val lang3 = if (lang.lowercase() == "en") "eng" else lang.lowercase()
        val segments = mutableListOf<String>()
        if (!movieHash.isNullOrBlank()) {
            segments.add("moviebytesize-${videoFile.length()}")
            segments.add("moviehash-$movieHash")
        } else {
            segments.add("query-${URLEncoder.encode(videoFile.nameWithoutExtension, "UTF-8")}")
        }
        segments.add("sublanguageid-$lang3")
        val url = "https://rest.opensubtitles.org/search/${segments.joinToString("/")}"
        val headers = JSONObject().put("X-User-Agent", "TemporaryUserAgent").toString()
        val resp = HttpBridge.execute("GET", url, headers, null, 15)
        if (!resp.ok) return emptyList()

        val out = mutableListOf<Candidate>()
        val arr = try {
            JSONArray(resp.body)
        } catch (_: Exception) {
            null
        } ?: return out

        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val dl = item.optString("SubDownloadLink", "")
            if (dl.isBlank()) continue
            val matchedBy = item.optString("MatchedBy", "")
            out.add(
                Candidate(
                    provider = "opensubtitles",
                    id = item.optString("IDSubtitleFile"),
                    fileId = null,
                    downloadUrl = dl,
                    isHashMatch = matchedBy.equals("moviehash", ignoreCase = true),
                    hearingImpaired = item.optString("SubHearingImpaired", "0") == "1",
                    matchScore = if (matchedBy.equals("moviehash", ignoreCase = true)) 100 else 40
                )
            )
        }
        return out
    }

    private fun downloadCandidate(cand: Candidate, cfg: Config): String? {
        var dlUrl = cand.downloadUrl
        if (cand.provider == "opensubtitlescom" && cand.fileId != null) {
            val headers = JSONObject()
                .put("Api-Key", cfg.osApiKey)
                .put("Accept", "application/json")
                .put("Content-Type", "application/json")
                .toString()
            val body = JSONObject().put("file_id", cand.fileId).toString()
            val resp = HttpBridge.execute("POST", "https://api.opensubtitles.com/api/v1/download", headers, body, 15)
            if (!resp.ok) return null
            dlUrl = try {
                JSONObject(resp.body).optString("link", "")
            } catch (_: Exception) {
                ""
            }
        }
        if (dlUrl.isNullOrBlank()) return null

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(dlUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 15000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "TemporaryUserAgent")
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = HttpBridge.readBoundedBytes(conn.inputStream, 4 * 1024 * 1024)
            val decoded = if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
            } else {
                bytes
            }
            String(decoded, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
