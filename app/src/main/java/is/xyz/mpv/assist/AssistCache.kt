package `is`.xyz.mpv.assist

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest

internal class AssistCache(private val rootDir: File, private val maxBytes: Long = 32L * 1024L * 1024L) {
    private val fpDir = File(rootDir, "fp")
    private val segFile = File(rootDir, "segments.json")
    private val verifiedFile = File(rootDir, "verified_subs.tsv")
    private val savedSubsDir = File(rootDir, "saved_subs")
    private val lock = Any()

    init {
        rootDir.mkdirs()
        fpDir.mkdirs()
        savedSubsDir.mkdirs()
    }

    fun savedSubsDirectory(): File {
        savedSubsDir.mkdirs()
        return savedSubsDir
    }

    fun getSegmentEntry(key: String): JSONObject? = synchronized(lock) {
        loadSegmentsLocked().optJSONObject(key)?.let { JSONObject(it.toString()) }
    }

    fun putSegmentEntry(key: String, entry: JSONObject) = synchronized(lock) {
        val all = loadSegmentsLocked()
        all.put(key, entry)
        atomicWriteText(segFile, all.toString())
        enforceBudgetLocked()
    }

    fun getFingerprint(key: String): IntArray? = synchronized(lock) {
        val f = File(fpDir, sha256Hex(key) + ".fp")
        if (!f.isFile) return null
        return try {
            f.setLastModified(System.currentTimeMillis())
            DataInputStream(f.inputStream().buffered()).use { dis ->
                val count = dis.readInt()
                if (count <= 0 || count > 1_000_000) return null
                IntArray(count) { dis.readInt() }
            }
        } catch (_: Exception) {
            f.delete()
            null
        }
    }

    fun putFingerprint(key: String, fp: IntArray) = synchronized(lock) {
        val f = File(fpDir, sha256Hex(key) + ".fp")
        val tmp = File(fpDir, f.name + ".tmp")
        try {
            DataOutputStream(tmp.outputStream().buffered()).use { dos ->
                dos.writeInt(fp.size)
                for (v in fp) dos.writeInt(v)
            }
            if (!tmp.renameTo(f)) {
                tmp.copyTo(f, overwrite = true)
                tmp.delete()
            }
        } catch (_: Exception) {
            tmp.delete()
        }
        enforceBudgetLocked()
    }

    fun isVerifiedSub(subPath: String, size: Long, mtimeSec: Long): Boolean = synchronized(lock) {
        if (!verifiedFile.isFile) return false
        return try {
            verifiedFile.useLines { lines ->
                lines.any { line ->
                    val parts = line.split('\t')
                    parts.size == 3 &&
                        parts[0] == subPath &&
                        parts[1] == size.toString() &&
                        parts[2] == mtimeSec.toString()
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    fun recordVerifiedSub(subPath: String, size: Long, mtimeSec: Long) = synchronized(lock) {
        val kept = mutableListOf<String>()
        if (verifiedFile.isFile) {
            try {
                verifiedFile.forEachLine { raw ->
                    if (raw.isNotBlank() && !raw.startsWith("$subPath\t")) {
                        kept.add(raw)
                    }
                }
            } catch (_: Exception) {
            }
        }
        kept.add("$subPath\t$size\t$mtimeSec")
        val trimmed = if (kept.size > 2000) kept.subList(kept.size - 2000, kept.size) else kept
        atomicWriteText(verifiedFile, trimmed.joinToString("\n") + "\n")
    }

    private fun loadSegmentsLocked(): JSONObject {
        if (!segFile.isFile) return JSONObject()
        return try {
            JSONObject(segFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun atomicWriteText(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (_: Exception) {
            tmp.delete()
        }
    }

    private fun enforceBudgetLocked() {
        val files = fpDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
        var total = files.sumOf { it.length() } + segFile.length() + verifiedFile.length()
        if (total <= maxBytes) return
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (total <= (maxBytes * 3) / 4) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append("%02x".format(b))
        return sb.toString()
    }

    companion object {
        fun rangeToJson(range: Pair<Double, Double>): JSONArray =
            JSONArray().put(range.first).put(range.second)
    }
}
