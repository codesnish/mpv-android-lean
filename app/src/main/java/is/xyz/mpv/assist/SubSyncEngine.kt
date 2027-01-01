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
import java.util.zip.InflaterInputStream
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

/**
 * Exact native port of desktop tools/autosub_synced.py (Subliminal behavior 1:1).
 * Supports OpenSubtitles.com, BSPlayer SOAP, and OpenSubtitles.org movie hashing,
 * release-metadata candidate ranking, embedded timing-reference sync verification,
 * constant-offset SRT auto-alignment, bilingual CJK stripping, and verified caching.
 */
internal object SubSyncEngine {
    private val CJK_RE = Regex("""[\u3040-\u30ff\u4e00-\u9fff\uac00-\ud7af]""")
    private val SRT_TIME_RE = Regex("""(\d+):(\d+):(\d+)[,.](\d+)\s*-->""")
    private val SRT_RANGE_RE = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{3})(\s*-->\s*)(\d{1,2}):(\d{2}):(\d{2})[,.](\d{3})""")
    private val ASS_TIME_RE = Regex("""^Dialogue:\s*\d+,(\d+):(\d+):(\d+)\.(\d+),""", RegexOption.MULTILINE)
    private val SXXEXX_RE = Regex("""(?i)(?:^|[\s._\-\(\[])S(\d{1,2})[\s._\-]?E(\d{1,3})(?:$|[\s._\-\)\]])""")
    private val TOKEN_SPLIT_RE = Regex("""[^\p{L}\p{N}]+""")
    private val BSPLAYER_SUBDOMAINS = arrayOf(
        "s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9",
        "s101", "s102", "s103", "s104", "s105", "s106", "s107", "s108", "s109"
    )
    private const val BSPLAYER_UA = "BSPlayer/2.x (1022.12360)"
    private const val DEFAULT_OSCOM_API_KEY = "mij33pjc3kOlup1qOKxnWWxvle2kFbMH"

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
        val releaseName: String,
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

    private fun estimateConstantShift(cues: DoubleArray, refWindows: Array<DoubleArray>): Double? {
        if (cues.size < 20 || refWindows.isEmpty()) return null
        val offsets = ArrayList<Double>()
        for (ref in refWindows) {
            for (r in ref) {
                var idx = cues.binarySearch(r)
                if (idx < 0) idx = -(idx + 1)
                var bestDiff = 999.0
                if (idx < cues.size) {
                    val d = r - cues[idx]
                    if (abs(d) < abs(bestDiff)) bestDiff = d
                }
                if (idx > 0) {
                    val d = r - cues[idx - 1]
                    if (abs(d) < abs(bestDiff)) bestDiff = d
                }
                if (abs(bestDiff) <= 30.0) offsets.add(bestDiff)
            }
        }
        if (offsets.size < 10) return null
        val delta = median(offsets.toDoubleArray())
        return if (abs(delta) in 0.30..30.0) delta else null
    }

    private fun formatSrtTime(secRaw: Double): String {
        val msTotal = kotlin.math.max(0L, kotlin.math.round(secRaw * 1000.0).toLong())
        val h = msTotal / 3_600_000L
        val m = (msTotal % 3_600_000L) / 60_000L
        val s = (msTotal % 60_000L) / 1000L
        val ms = msTotal % 1000L
        return "%02d:%02d:%02d,%03d".format(h, m, s, ms)
    }

    private fun shiftSrtText(text: String, deltaSec: Double): String =
        SRT_RANGE_RE.replace(text) { m ->
            val s1 = m.groupValues[1].toInt() * 3600.0 + m.groupValues[2].toInt() * 60.0 +
                m.groupValues[3].toInt() + m.groupValues[4].toInt() / 1000.0 + deltaSec
            val s2 = m.groupValues[6].toInt() * 3600.0 + m.groupValues[7].toInt() * 60.0 +
                m.groupValues[8].toInt() + m.groupValues[9].toInt() / 1000.0 + deltaSec
            "${formatSrtTime(s1)}${m.groupValues[5]}${formatSrtTime(kotlin.math.max(s1 + 0.05, s2))}"
        }

    private fun tryAutoShiftSrt(rawText: String, refWindows: Array<DoubleArray>): Pair<Double, String>? {
        if (!SRT_RANGE_RE.containsMatchIn(rawText)) return null
        val cues = parseSubCues(rawText)
        val delta = estimateConstantShift(cues, refWindows) ?: return null
        val shiftedCues = DoubleArray(cues.size) { cues[it] + delta }
        val score = scoreAgainstReference(shiftedCues, refWindows)
        if (!score.synced || score.within1sRatio < 0.80 || score.medianError > 0.35) return null
        return score.medianError to shiftSrtText(rawText, delta)
    }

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
        if (replacement != null) {
            return Result("REPLACED", replacement)
        }

        // If no online zero-offset match was found, align the existing SRT if it has a constant offset.
        val shifted = tryAutoShiftSrt(text, refWindows)
        if (shifted != null) {
            val savedFile = try {
                subFile.writeText(shifted.second, Charsets.UTF_8)
                subFile
            } catch (_: Exception) {
                val fallback = File(cache.savedSubsDirectory(), subFile.name)
                fallback.writeText(shifted.second, Charsets.UTF_8)
                fallback
            }
            cache.recordVerifiedSub(savedFile.absolutePath, savedFile.length(), savedFile.lastModified() / 1000L)
            return Result("REPLACED", savedFile.absolutePath)
        }

        return Result("UNSYNCED")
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
        var bestShiftedMed = Double.MAX_VALUE
        var bestShiftedText: String? = null

        val candidates = mutableListOf<Candidate>()
        val apiKey = cfg.osApiKey.ifBlank { DEFAULT_OSCOM_API_KEY }
        val osToken = if (cfg.osUsername.isNotBlank() && cfg.osPassword.isNotBlank() && !isCancelled()) {
            loginOpenSubtitlesCom(cfg.osUsername, cfg.osPassword, apiKey)
        } else {
            null
        }

        // 1) BSPlayer SOAP (hash-matched exact releases, zero credentials needed)
        if (!movieHash.isNullOrBlank() && !isCancelled()) {
            candidates.addAll(searchBSPlayer(videoFile, movieHash, lang))
        }
        // 2) OpenSubtitles.com REST API v1 (when logged in or custom API key provided)
        if ((osToken != null || cfg.osApiKey.isNotBlank()) && !isCancelled()) {
            candidates.addAll(searchOpenSubtitlesCom(videoFile, movieHash, lang, apiKey, osToken))
        }
        // 3) OpenSubtitles legacy REST (hash + title/episode fallback when timing reference exists)
        if (!isCancelled()) {
            candidates.addAll(searchOpenSubtitlesOrg(videoFile, movieHash, lang, hasRef))
        }

        val seenIds = HashSet<String>()
        val deduped = candidates.filter { seenIds.add("${it.provider}:${it.id}") }

        // Rank hash matches by release-metadata similarity (exact stem/source/res/group) then non-HI.
        val hashed = deduped.filter { it.isHashMatch }
            .sortedWith(compareByDescending<Candidate> { it.matchScore }.thenBy { it.hearingImpaired })
            .take(5)
        val nonHashed = if (hasRef) {
            deduped.filterNot { it.isHashMatch }
                .sortedWith(compareByDescending<Candidate> { it.matchScore }.thenBy { it.hearingImpaired })
                .take(8)
        } else {
            emptyList()
        }

        val batches = listOf(hashed, nonHashed)
        outer@ for (batch in batches) {
            for (cand in batch) {
                if (isCancelled()) return null
                val rawText = downloadCandidate(cand, apiKey, osToken) ?: continue
                val isBilingual = !foreignWanted && CJK_RE.containsMatchIn(rawText)
                val med = if (hasRef) {
                    val score = scoreAgainstReference(parseSubCues(rawText), refWindows)
                    if (!score.synced) {
                        if (!isBilingual) {
                            val shifted = tryAutoShiftSrt(rawText, refWindows)
                            if (shifted != null && shifted.first < bestShiftedMed) {
                                bestShiftedMed = shifted.first
                                bestShiftedText = shifted.second
                            }
                        }
                        continue
                    }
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

        val finalText = bestCleanText
            ?: bestBilingualText?.let { stripCjk(it) }
            ?: bestShiftedText
            ?: return null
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

    private fun computeReleaseMatchScore(videoStem: String, subName: String, isHashMatch: Boolean): Int {
        var score = if (isHashMatch) 100 else 0
        val vNorm = videoStem.lowercase()
        val sNorm = subName.substringBeforeLast('.').lowercase()
        if (sNorm.isBlank()) return score
        if (vNorm == sNorm) return score + 100

        val vTokens = TOKEN_SPLIT_RE.split(vNorm).filter { it.length >= 2 }.toSet()
        val sTokens = TOKEN_SPLIT_RE.split(sNorm).filter { it.length >= 2 }.toSet()
        val overlap = vTokens.intersect(sTokens)
        score += overlap.size * 5

        // Bonus for matching source, resolution, and codec tokens (Subliminal get_matches parity).
        val highValue = setOf(
            "bluray", "bdrip", "brrip", "remux", "webdl", "webrip", "web", "hdtv", "dvdrip",
            "2160p", "1080p", "720p", "480p",
            "x265", "h265", "hevc", "x264", "h264", "av1"
        )
        for (tok in highValue) {
            if (tok in vTokens && tok in sTokens) score += 15
        }
        // Penalize mismatched source (e.g., HDTV subtitle for BluRay video).
        val vBluRay = "bluray" in vTokens || "bdrip" in vTokens || "brrip" in vTokens
        val sHdtv = "hdtv" in sTokens || "webrip" in sTokens
        if (vBluRay && sHdtv) score -= 25
        return score
    }

    private fun loginOpenSubtitlesCom(username: String, password: String, apiKey: String): String? {
        val headers = JSONObject()
            .put("Api-Key", apiKey)
            .put("User-Agent", "Subliminal v2.2")
            .put("Accept", "*/*")
            .put("Content-Type", "application/json")
            .toString()
        val body = JSONObject()
            .put("username", username)
            .put("password", password)
            .toString()
        val resp = HttpBridge.execute("POST", "https://api.opensubtitles.com/api/v1/login", headers, body, 12)
        if (!resp.ok) return null
        return try {
            JSONObject(resp.body).optString("token", "").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun searchBSPlayer(
        videoFile: File,
        movieHash: String,
        lang: String
    ): List<Candidate> {
        val lang3 = if (lang.lowercase() == "en") "eng" else lang.lowercase()
        val subdomains = BSPLAYER_SUBDOMAINS.toMutableList().apply { shuffle() }.take(3)
        var endpoint: String? = null
        var token: String? = null

        for (sub in subdomains) {
            val url = "http://$sub.api.bsplayer-subtitles.com/v1.php"
            val loginXml = bsPlayerSoapCall(
                url,
                "logIn",
                "<username></username><password></password><AppID>BSPlayer v2.67</AppID>"
            ) ?: continue
            val status = extractXmlTag(loginXml, "status")
            val data = extractXmlTag(loginXml, "data")
            if (status == "OK" && !data.isNullOrBlank()) {
                endpoint = url
                token = data
                break
            }
        }
        if (endpoint == null || token == null) return emptyList()

        val out = mutableListOf<Candidate>()
        try {
            val searchParams = "<handle>$token</handle>" +
                "<movieHash>$movieHash</movieHash>" +
                "<movieSize>${videoFile.length()}</movieSize>" +
                "<languageId>$lang3</languageId>" +
                "<imdbId>*</imdbId>"
            val searchXml = bsPlayerSoapCall(endpoint, "searchSubtitles", searchParams) ?: return emptyList()
            if (extractXmlTag(searchXml, "status") != "OK") return emptyList()

            val itemRe = Regex("""<item[^>]*>(.*?)</item>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            for (m in itemRe.findAll(searchXml)) {
                val block = m.groupValues[1]
                val subId = extractXmlTag(block, "subID") ?: continue
                val subName = unescapeXml(extractXmlTag(block, "subName") ?: "")
                val dl = unescapeXml(extractXmlTag(block, "subDownloadLink") ?: "")
                if (dl.isBlank()) continue
                val hi = subName.lowercase().let { it.contains(".hi.") || it.contains("sdh") }
                out.add(
                    Candidate(
                        provider = "bsplayer",
                        id = subId,
                        fileId = null,
                        downloadUrl = dl,
                        releaseName = subName,
                        isHashMatch = true,
                        hearingImpaired = hi,
                        matchScore = computeReleaseMatchScore(videoFile.nameWithoutExtension, subName, true)
                    )
                )
            }
        } finally {
            bsPlayerSoapCall(endpoint, "logOut", "<handle>$token</handle>")
        }
        return out
    }

    private fun bsPlayerSoapCall(url: String, funcName: String, params: String): String? {
        val envelope = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<SOAP-ENV:Envelope xmlns:SOAP-ENV=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "xmlns:SOAP-ENC=\"http://schemas.xmlsoap.org/soap/encoding/\" " +
            "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" " +
            "xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\" xmlns:ns1=\"$url\">" +
            "<SOAP-ENV:Body SOAP-ENV:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<ns1:$funcName>$params</ns1:$funcName></SOAP-ENV:Body></SOAP-ENV:Envelope>"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("User-Agent", BSPLAYER_UA)
                setRequestProperty("Content-Type", "text/xml; charset=utf-8")
                setRequestProperty("Connection", "close")
                setRequestProperty("SOAPAction", "\"http://api.bsplayer-subtitles.com/v1.php#$funcName\"")
                setRequestProperty("Accept-Encoding", "gzip")
            }
            conn.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            val raw = if ("gzip".equals(conn.contentEncoding, ignoreCase = true)) {
                GZIPInputStream(conn.inputStream)
            } else {
                conn.inputStream
            }
            String(HttpBridge.readBoundedBytes(raw, 2 * 1024 * 1024), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun extractXmlTag(xml: String, tag: String): String? {
        val re = Regex("""<$tag(?:\s[^>]*)?>([^<]*)</$tag>""", RegexOption.IGNORE_CASE)
        return re.find(xml)?.groupValues?.get(1)?.trim()
    }

    private fun unescapeXml(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")

    private fun searchOpenSubtitlesCom(
        videoFile: File,
        movieHash: String?,
        lang: String,
        apiKey: String,
        token: String?
    ): List<Candidate> {
        val params = mutableListOf("languages=${URLEncoder.encode(lang, "UTF-8")}")
        if (!movieHash.isNullOrBlank()) params.add("moviehash=$movieHash")
        params.add("query=${URLEncoder.encode(videoFile.nameWithoutExtension, "UTF-8")}")
        val url = "https://api.opensubtitles.com/api/v1/subtitles?${params.joinToString("&")}"
        val hdrObj = JSONObject()
            .put("Api-Key", apiKey)
            .put("User-Agent", "Subliminal v2.2")
            .put("Accept", "*/*")
        if (!token.isNullOrBlank()) hdrObj.put("Authorization", "Bearer $token")
        val resp = HttpBridge.execute("GET", url, hdrObj.toString(), null, 15)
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
            val isHash = attrs.optBoolean("moviehash_match", false)
            val relName = attrs.optString("release", fileObj.optString("file_name", ""))
            out.add(
                Candidate(
                    provider = "opensubtitlescom",
                    id = item.optString("id"),
                    fileId = fileId,
                    downloadUrl = null,
                    releaseName = relName,
                    isHashMatch = isHash,
                    hearingImpaired = attrs.optBoolean("hearing_impaired", false),
                    matchScore = computeReleaseMatchScore(videoFile.nameWithoutExtension, relName, isHash)
                )
            )
        }
        return out
    }

    private fun searchOpenSubtitlesOrg(
        videoFile: File,
        movieHash: String?,
        lang: String,
        includeTitleFallback: Boolean
    ): List<Candidate> {
        val lang3 = if (lang.lowercase() == "en") "eng" else lang.lowercase()
        val out = mutableListOf<Candidate>()

        if (!movieHash.isNullOrBlank()) {
            val hashUrl = "https://rest.opensubtitles.org/search/moviebytesize-${videoFile.length()}/moviehash-$movieHash/sublanguageid-$lang3"
            out.addAll(fetchOpenSubtitlesOrg(hashUrl, videoFile.nameWithoutExtension))
        }

        if (includeTitleFallback || movieHash.isNullOrBlank()) {
            val stem = videoFile.nameWithoutExtension
            val m = SXXEXX_RE.find(stem)
            val queryUrl = if (m != null) {
                val title = stem.substring(0, m.range.first)
                    .replace(Regex("""[._]+"""), " ")
                    .replace(Regex("""\(\d{4}\)"""), "")
                    .trim(' ', '-', '_')
                val season = m.groupValues[1].toInt()
                val episode = m.groupValues[2].toInt()
                val q = URLEncoder.encode(title.ifBlank { stem }, "UTF-8").replace("+", "%20")
                // OpenSubtitles REST requires alphabetical path parameters.
                "https://rest.opensubtitles.org/search/episode-$episode/query-$q/season-$season/sublanguageid-$lang3"
            } else {
                val q = URLEncoder.encode(stem.replace(Regex("""[._]+"""), " ").trim(), "UTF-8").replace("+", "%20")
                "https://rest.opensubtitles.org/search/query-$q/sublanguageid-$lang3"
            }
            out.addAll(fetchOpenSubtitlesOrg(queryUrl, videoFile.nameWithoutExtension))
        }
        return out
    }

    private fun fetchOpenSubtitlesOrg(url: String, videoStem: String): List<Candidate> {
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
            val isHash = matchedBy.equals("moviehash", ignoreCase = true)
            val subName = item.optString("SubFileName", "")
            out.add(
                Candidate(
                    provider = "opensubtitles",
                    id = item.optString("IDSubtitleFile"),
                    fileId = null,
                    downloadUrl = dl,
                    releaseName = subName,
                    isHashMatch = isHash,
                    hearingImpaired = item.optString("SubHearingImpaired", "0") == "1",
                    matchScore = computeReleaseMatchScore(videoStem, subName, isHash)
                )
            )
        }
        return out
    }

    private fun downloadCandidate(cand: Candidate, apiKey: String, token: String?): String? {
        var dlUrl = cand.downloadUrl
        if (cand.provider == "opensubtitlescom" && cand.fileId != null) {
            val hdrObj = JSONObject()
                .put("Api-Key", apiKey)
                .put("User-Agent", "Subliminal v2.2")
                .put("Accept", "*/*")
                .put("Content-Type", "application/json")
            if (!token.isNullOrBlank()) hdrObj.put("Authorization", "Bearer $token")
            val body = JSONObject().put("file_id", cand.fileId).toString()
            val resp = HttpBridge.execute("POST", "https://api.opensubtitles.com/api/v1/download", hdrObj.toString(), body, 15)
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
                setRequestProperty(
                    "User-Agent",
                    if (cand.provider == "bsplayer") BSPLAYER_UA else "TemporaryUserAgent"
                )
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = HttpBridge.readBoundedBytes(conn.inputStream, 4 * 1024 * 1024)
            val decoded = when {
                bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte() ->
                    GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
                bytes.size >= 2 && bytes[0] == 0x78.toByte() ->
                    InflaterInputStream(bytes.inputStream()).use { it.readBytes() }
                else ->try {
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
