package `is`.xyz.mpv.assist

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * Exact native port of desktop tools/gap_detect.py.
 * Matches Chromaprint raw fingerprints against neighbouring episodes in the same directory.
 */
internal object GapMatcher {
    const val ITEM_SEC = 1365.0 / 11025.0
    private val VIDEO_TYPES = setOf("mkv", "mp4", "m4v", "avi", "mov", "webm", "ts")

    data class MediaEntry(
        val name: String,
        val size: Long,
        val mtimeSec: Long,
        val openFd: () -> ParcelFileDescriptor?
    )

    fun window(kind: String, duration: Double): Pair<Double, Double> {
        return if (kind == "intro") {
            0.0 to min(600.0, duration / 3.0)
        } else {
            max(0.0, duration - 240.0) to min(240.0, duration)
        }
    }

    /**
     * Exact port of gap_detect.py:longest_match().
     * Returns (start, end) item indexes in `a` of the longest run also heard in `b`.
     */
    fun longestMatch(a: IntArray, b: IntArray): Pair<Int, Int> {
        if (a.isEmpty() || b.isEmpty()) return 0 to 0
        var bestStart = 0
        var bestEnd = 0
        val maxGap = (1.5 / ITEM_SEC).toInt()
        val na = a.size
        val nb = b.size

        for (shift in (-na + 1) until nb) {
            val first = max(0, -shift)
            val last = min(na, nb - shift)
            if (last - first <= bestEnd - bestStart) continue

            var start = -1
            var end = 0
            var hits = 0
            for (i in first..last) {
                val matched = i < last && Integer.bitCount(a[i] xor b[i + shift]) <= 6
                if (matched) {
                    if (start < 0 || i - end > maxGap) {
                        start = i
                        hits = 0
                    }
                    end = i + 1
                    hits++
                } else if (start >= 0 && (i == last || i - end >= maxGap)) {
                    val runLen = end - start
                    if (runLen > bestEnd - bestStart && hits >= 0.6 * runLen) {
                        bestStart = start
                        bestEnd = end
                    }
                    start = -1
                }
            }
        }
        return bestStart to bestEnd
    }

    fun detectForKind(
        target: MediaEntry,
        neighbors: List<MediaEntry>,
        kind: String,
        cache: AssistCache,
        jobId: Long,
        isCancelled: () -> Boolean
    ): Pair<Double, Double>? {
        if (neighbors.isEmpty() || isCancelled()) return null
        val duration = probeDuration(target, jobId)
        if (duration <= 0.0 || isCancelled()) return null

        val (start, length) = window(kind, duration)
        val mine = getOrComputeFingerprint(target, kind, start, length, cache, jobId) ?: return null
        if (isCancelled()) return null

        var best: Pair<Double, Double>? = null
        for (other in neighbors) {
            if (isCancelled()) return null
            val otherDur = probeDuration(other, jobId)
            if (otherDur <= 0.0) continue
            val (oStart, oLen) = window(kind, otherDur)
            val otherFp = getOrComputeFingerprint(other, kind, oStart, oLen, cache, jobId) ?: continue
            if (isCancelled()) return null

            val (first, last) = longestMatch(mine, otherFp)
            val s = round2(start + first * ITEM_SEC)
            val e = round2(start + last * ITEM_SEC)
            val span = e - s
            if (span < 15.0 || span > 120.0) continue
            if (kind == "outro" && e < duration - 60.0) continue

            if (best == null || span > (best.second - best.first)) {
                best = s to e
            }
        }
        return best
    }

    fun detectAll(
        context: Context,
        path: String,
        kinds: List<String>,
        cache: AssistCache,
        jobId: Long,
        isCancelled: () -> Boolean
    ): JSONObject {
        val out = JSONObject()
        val (target, neighbors) = resolveLocalOrContent(context, path) ?: return out
        val neighborSig = neighbors.joinToString(",") { "${it.name}:${it.size}" }
        val cacheKey = "${target.name}|${target.size}|$neighborSig"
        val entry = cache.getSegmentEntry(cacheKey) ?: JSONObject()

        // Prioritize intro before outro so intro skip is ready before the intro plays.
        val ordered = kinds.sortedBy { if (it == "intro") 0 else 1 }
        var dirty = false
        for (kind in ordered) {
            if (isCancelled()) return JSONObject()
            if (kind != "intro" && kind != "outro") continue
            if (!entry.has(kind)) {
                val found = detectForKind(target, neighbors, kind, cache, jobId, isCancelled)
                if (isCancelled()) return JSONObject()
                if (found != null) {
                    entry.put(kind, AssistCache.rangeToJson(found))
                } else {
                    entry.put(kind, JSONObject.NULL)
                }
                dirty = true
            }
            val arr = entry.optJSONArray(kind)
            if (arr != null && arr.length() == 2) {
                out.put(kind, arr)
            }
        }
        if (dirty && !isCancelled()) {
            cache.putSegmentEntry(cacheKey, entry)
        }
        return out
    }

    private fun probeDuration(entry: MediaEntry, jobId: Long): Double {
        val pfd = entry.openFd() ?: return -1.0
        return pfd.use { NativeMediaAssist.nativeProbeDuration(it.fd, jobId) }
    }

    private fun getOrComputeFingerprint(
        entry: MediaEntry,
        kind: String,
        startSec: Double,
        lengthSec: Double,
        cache: AssistCache,
        jobId: Long
    ): IntArray? {
        val fpKey = "${entry.name}|${entry.size}|${entry.mtimeSec}|$kind|${round2(startSec)}|${round2(lengthSec)}"
        cache.getFingerprint(fpKey)?.let { return it }
        val pfd = entry.openFd() ?: return null
        val fp = pfd.use {
            NativeMediaAssist.nativeFingerprintAudio(it.fd, startSec, lengthSec, jobId)
        } ?: return null
        cache.putFingerprint(fpKey, fp)
        return fp
    }

    private fun resolveLocalOrContent(context: Context, path: String): Pair<MediaEntry, List<MediaEntry>>? {
        if (path.startsWith("content://")) {
            val uri = Uri.parse(path)
            val pfd = try {
                context.contentResolver.openFileDescriptor(uri, "r")
            } catch (_: Exception) {
                null
            } ?: return null
            // Without a folder tree grant for content://, neighbors are unavailable; fall back to online DBs.
            pfd.close()
            return null
        }

        val file = File(path)
        if (!file.isFile || !file.canRead()) return null
        val parent = file.parentFile ?: return null
        val siblings = parent.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in VIDEO_TYPES && it.canRead() }
            ?.sortedBy { it.name }
            ?: return null

        val idx = siblings.indexOfFirst { it.absolutePath == file.absolutePath }
        if (idx < 0) return null

        fun toEntry(f: File) = MediaEntry(
            name = f.name,
            size = f.length(),
            mtimeSec = f.lastModified() / 1000L,
            openFd = {
                try {
                    ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
                } catch (_: Exception) {
                    null
                }
            }
        )

        val neigh = mutableListOf<MediaEntry>()
        if (idx > 0) neigh.add(toEntry(siblings[idx - 1]))
        if (idx + 1 < siblings.size) neigh.add(toEntry(siblings[idx + 1]))
        return toEntry(file) to neigh
    }

    private fun round2(v: Double): Double = round(v * 100.0) / 100.0
}
