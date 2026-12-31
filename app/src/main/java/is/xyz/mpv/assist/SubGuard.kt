package `is`.xyz.mpv.assist

import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

/**
 * Exact native port of desktop tools/sub_guard.py.
 * Adjusts jumpskip intro/outro boundaries so spoken dialogue is not clipped.
 */
internal object SubGuard {
    data class Cue(val start: Double, val end: Double)

    private val TIME_RE = Regex(
        """(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})"""
    )
    private val ASS_EVENT_RE = Regex(
        """^Dialogue:\s*[^,]*,(\d+):(\d{2}):(\d{2})\.(\d{1,3}),(\d+):(\d{2}):(\d{2})\.(\d{1,3}),[^,]*,[^,]*,[^,]*,[^,]*,[^,]*,[^,]*,(.*)$"""
    )
    private val ASS_TAG_RE = Regex("""\{\\[^}]*\}""")
    private val HTML_TAG_RE = Regex("""<[^>]*>""")
    private val SFX_RE = Regex("""\[[^\]]*\]|\([^)]*\)""")
    private val ALNUM_RE = Regex("""[A-Za-z0-9]""")

    private fun toSec(h: String, m: String, s: String, frac: String): Double {
        val scale = 10.0.pow(frac.length)
        return h.toInt() * 3600.0 + m.toInt() * 60.0 + s.toInt() + frac.toInt() / scale
    }

    fun isDialogue(text: String): Boolean {
        if (text.isEmpty()) return false
        val clean = HTML_TAG_RE.replace(ASS_TAG_RE.replace(text, ""), "")
            .replace("\\N", " ")
            .replace("\\n", " ")
            .trim()
        if (clean.isEmpty()) return false
        if (clean.contains('♪') || clean.contains('♫')) return false
        val withoutSfx = SFX_RE.replace(clean, "")
        return ALNUM_RE.containsMatchIn(withoutSfx)
    }

    fun parseSrtVtt(content: String): List<Cue> {
        val cues = mutableListOf<Cue>()
        val blocks = content.trim().split(Regex("""\r?\n\r?\n+"""))
        for (block in blocks) {
            val lines = block.lines()
            for (i in lines.indices) {
                val m = TIME_RE.find(lines[i]) ?: continue
                val start = toSec(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
                val end = toSec(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
                val text = lines.subList(i + 1, lines.size).joinToString(" ").trim()
                if (end > start && isDialogue(text)) {
                    cues.add(Cue(start, end))
                }
                break
            }
        }
        return cues.sortedWith(compareBy<Cue> { it.start }.thenBy { it.end })
    }

    fun parseAss(content: String): List<Cue> {
        val cues = mutableListOf<Cue>()
        for (line in content.lineSequence()) {
            val m = ASS_EVENT_RE.matchEntire(line.trim()) ?: continue
            val start = toSec(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
            val end = toSec(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
            if (end > start && isDialogue(m.groupValues[9])) {
                cues.add(Cue(start, end))
            }
        }
        return cues.sortedWith(compareBy<Cue> { it.start }.thenBy { it.end })
    }

    fun guardStart(cues: List<Cue>, startSec: Double, maxShift: Double = 15.0, maxGap: Double = 4.0): Double {
        var anchorIdx: Int? = null
        for (idx in cues.indices) {
            val c = cues[idx]
            if (c.start <= startSec + 1.0 && c.end > startSec - 0.5) {
                anchorIdx = idx
            } else if (c.start > startSec + 1.0) {
                break
            }
        }

        if (anchorIdx == null) {
            var prevEnd: Double? = null
            for (idx in cues.indices) {
                val c = cues[idx]
                if (c.end <= startSec) {
                    prevEnd = c.end
                } else if (prevEnd != null && c.start - prevEnd <= maxGap && c.start <= startSec + maxGap) {
                    anchorIdx = idx
                    break
                } else {
                    break
                }
            }
        }

        val anchor = anchorIdx ?: return startSec
        var lastEnd = cues[anchor].end
        for (i in (anchor + 1) until cues.size) {
            val c = cues[i]
            if (c.start - lastEnd <= maxGap && c.end <= startSec + maxShift) {
                lastEnd = max(lastEnd, c.end)
            } else {
                break
            }
        }

        val newStart = min(startSec + maxShift, lastEnd + 0.5)
        return if (newStart > startSec + 0.25) round2(newStart) else startSec
    }

    fun guardEnd(cues: List<Cue>, startSec: Double, endSec: Double, maxShift: Double = 15.0): Double {
        val windowStart = max(startSec + 10.0, endSec - maxShift)
        var earliestStart: Double? = null
        for (c in cues) {
            if (c.end <= windowStart) continue
            if (c.start >= endSec + 0.25) break
            if (c.start >= windowStart || c.end > windowStart) {
                earliestStart = c.start
                break
            }
        }
        val earliest = earliestStart ?: return endSec
        val newEnd = max(windowStart, earliest - 0.5)
        return if (newEnd < endSec - 0.25) round2(newEnd) else endSec
    }

    fun adjustSegments(
        videoPath: String,
        subFile: String?,
        subIndex: Int?,
        segmentsJson: String,
        jobId: Long
    ): JSONArray {
        val out = JSONArray()
        val segments = try {
            JSONArray(segmentsJson)
        } catch (_: Exception) {
            return out
        }

        val externalCues = loadExternalSubtitles(subFile)

        fun loadWindow(winStart: Double, winEnd: Double): List<Cue> {
            if (externalCues != null) {
                return externalCues.filter { it.end >= winStart && it.start <= winEnd }
            }
            if (subIndex == null || subIndex < 0) return emptyList()
            val f = File(videoPath)
            if (!f.isFile || !f.canRead()) return emptyList()
            val pairs = try {
                ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    NativeMediaAssist.nativeExtractEmbeddedSubCues(
                        pfd.fd, subIndex, max(0.0, winStart), winEnd, jobId
                    )
                }
            } catch (_: Exception) {
                null
            } ?: return emptyList()
            val list = ArrayList<Cue>(pairs.size / 2)
            var i = 0
            while (i + 1 < pairs.size) {
                list.add(Cue(pairs[i], pairs[i + 1]))
                i += 2
            }
            return list.sortedWith(compareBy<Cue> { it.start }.thenBy { it.end })
        }

        for (i in 0 until segments.length()) {
            val seg = segments.optJSONObject(i) ?: continue
            val segType = seg.optString("type", "")
            if (segType != "intro" && segType != "outro") continue

            val origStart = seg.optDouble("start_sec", Double.NaN)
            val origEnd = seg.optDouble("end_sec", Double.NaN)
            if (origStart.isNaN() || origEnd.isNaN()) continue

            var newStart = origStart
            var newEnd = origEnd

            if (segType == "outro") {
                val cues = loadWindow(origStart - 15.0, origStart + 20.0)
                if (cues.isNotEmpty()) {
                    newStart = guardStart(cues, origStart, maxShift = 15.0, maxGap = 4.0)
                }
            } else if (segType == "intro") {
                val cuesStart = loadWindow(origStart - 15.0, origStart + 20.0)
                if (cuesStart.isNotEmpty()) {
                    newStart = guardStart(cuesStart, origStart, maxShift = 15.0, maxGap = 3.5)
                }
                val cuesEnd = loadWindow(origEnd - 20.0, origEnd + 10.0)
                if (cuesEnd.isNotEmpty()) {
                    newEnd = guardEnd(cuesEnd, newStart, origEnd, maxShift = 15.0)
                }
            }

            if (newEnd - newStart >= 3.0 &&
                (abs(newStart - origStart) >= 0.25 || abs(newEnd - origEnd) >= 0.25)
            ) {
                out.put(
                    JSONObject()
                        .put("index", seg.optInt("index"))
                        .put("start_sec", newStart)
                        .put("end_sec", newEnd)
                        .put("orig_start", origStart)
                        .put("orig_end", origEnd)
                )
            }
        }
        return out
    }

    private fun loadExternalSubtitles(subFile: String?): List<Cue>? {
        if (subFile.isNullOrBlank()) return null
        val f = File(subFile)
        if (!f.isFile || !f.canRead()) return emptyList()
        val raw = f.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        val ext = f.extension.lowercase()
        return if (ext == "ass" || ext == "ssa") parseAss(raw) else parseSrtVtt(raw)
    }

    private fun round2(v: Double): Double = round(v * 100.0) / 100.0
}
