package `is`.xyz.mpv.assist

import android.content.Context
import android.os.Process
import android.util.Log
import `is`.xyz.mpv.MPVLib
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates all non-blocking native assist operations for mpv Lua scripts.
 *
 * Snappiness invariants:
 * - Never blocks libmpv's event_thread or the Android UI thread.
 * - Heavy audio/subtitle analysis runs on ONE low-priority background thread.
 * - Heavy analysis waits briefly until the first frame is presented (playback-restart) so cold start is untouched.
 * - Episode switches / teardown bump `activeJobId`, immediately cancelling any in-flight native FFmpeg decode.
 */
internal class MediaAssistCoordinator(private val appContext: Context) : MPVLib.ClientMessageObserver {
    private val cache = AssistCache(File(appContext.cacheDir, "lean_assist"))
    private val configDir = appContext.filesDir

    private val activeJobId = AtomicLong(1L)
    private val firstFrameReady = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)

    // Single low-priority thread for CPU/IO-bound native FFmpeg & Chromaprint analysis.
    private val analysisExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "mpv-lean-analysis").apply { isDaemon = true }
    }

    // Small bounded pool for async HTTPS lookups (jumpskip providers).
    private val httpExecutor = Executors.newFixedThreadPool(3) { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "mpv-lean-http").apply { isDaemon = true }
    }

    fun start() {
        MPVLib.addClientMessageObserver(this)
    }

    fun onStartFile() {
        firstFrameReady.set(false)
        cancelInFlightAnalysis()
    }

    fun onPlaybackRestart() {
        firstFrameReady.set(true)
    }

    fun onEndFile() {
        firstFrameReady.set(false)
        cancelInFlightAnalysis()
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        MPVLib.removeClientMessageObserver(this)
        cancelInFlightAnalysis()
        analysisExecutor.shutdownNow()
        httpExecutor.shutdownNow()
    }

    private fun cancelInFlightAnalysis(): Long {
        val next = activeJobId.incrementAndGet()
        NativeMediaAssist.nativeSetActiveJob(next)
        return next
    }

    override fun onClientMessage(args: Array<String>) {
        if (destroyed.get() || args.size < 2) return
        val cmd = args[0]
        val reqId = args[1]

        when (cmd) {
            "assist-http" -> handleHttp(reqId, args)
            "assist-gap-detect" -> handleGapDetect(reqId, args)
            "assist-sub-guard" -> handleSubGuard(reqId, args)
            "assist-sub-verify" -> handleSubVerify(reqId, args)
            "assist-sub-download" -> handleSubDownload(reqId, args)
            else -> Log.d(TAG, "Ignoring unknown assist message: $cmd")
        }
    }

    private fun handleHttp(reqId: String, args: Array<String>) {
        // args: [assist-http, reqId, targetScript, method, url, headersJson, body, timeoutSec]
        if (args.size < 5) return
        val target = args[2]
        val method = args[3]
        val url = args[4]
        val headersJson = args.getOrNull(5)
        val body = args.getOrNull(6)
        val timeoutSec = args.getOrNull(7)?.toIntOrNull() ?: 20
        val jobAtEnqueue = activeJobId.get()

        httpExecutor.execute {
            if (destroyed.get() || activeJobId.get() != jobAtEnqueue) return@execute
            val resp = HttpBridge.execute(method, url, headersJson, body, timeoutSec)
            if (destroyed.get() || activeJobId.get() != jobAtEnqueue) return@execute
            val status = if (resp.ok) "OK" else "ERR"
            val payload = if (resp.ok) resp.body else (resp.error ?: "HTTP ${resp.statusCode}")
            sendReply(target, "assist-http-reply", reqId, status, payload)
        }
    }

    private fun handleGapDetect(reqId: String, args: Array<String>) {
        // args: [assist-gap-detect, reqId, targetScript, videoPath, kindsCsv]
        if (args.size < 5) return
        val target = args[2]
        val videoPath = args[3]
        val kinds = args[4].split(",").filter { it == "intro" || it == "outro" }
        val jobId = activeJobId.get()

        analysisExecutor.execute {
            waitForFirstFrame(jobId)
            if (destroyed.get() || activeJobId.get() != jobId) return@execute
            val resultJson = try {
                GapMatcher.detectAll(appContext, videoPath, kinds, cache, jobId) {
                    destroyed.get() || activeJobId.get() != jobId
                }
            } catch (e: Exception) {
                Log.w(TAG, "GapMatcher error", e)
                JSONObject()
            }
            if (destroyed.get() || activeJobId.get() != jobId) return@execute
            sendReply(target, "assist-gap-reply", reqId, "OK", resultJson.toString())
        }
    }

    private fun handleSubGuard(reqId: String, args: Array<String>) {
        // args: [assist-sub-guard, reqId, targetScript, videoPath, subFile, subIndex, segmentsJson]
        if (args.size < 7) return
        val target = args[2]
        val videoPath = args[3]
        val subFile = args[4].ifBlank { null }
        val subIndex = args[5].toIntOrNull()
        val segmentsJson = args[6]
        val jobId = activeJobId.get()

        analysisExecutor.execute {
            if (destroyed.get() || activeJobId.get() != jobId) return@execute
            val adj = try {
                SubGuard.adjustSegments(videoPath, subFile, subIndex, segmentsJson, jobId)
            } catch (e: Exception) {
                Log.w(TAG, "SubGuard error", e)
                null
            }
            if (destroyed.get() || activeJobId.get() != jobId) return@execute
            sendReply(target, "assist-sub-guard-reply", reqId, "OK", adj?.toString() ?: "[]")
        }
    }

    private fun handleSubVerify(reqId: String, args: Array<String>) {
        // args: [assist-sub-verify, reqId, targetScript, videoPath, lang, subPath]
        if (args.size < 6) return
        val target = args[2]
        val videoPath = args[3]
        val lang = args[4]
        val subPath = args[5]
        val jobId = activeJobId.get()

        analysisExecutor.execute {
            waitForFirstFrame(jobId)
            if (destroyed.get() || activeJobId.get() != jobId) return@execute
            val res = try {
                SubSyncEngine.verifyExisting(appContext, configDir, cache, videoPath, lang, subPath, jobId) {
                    destroyed.get() || activeJobId.get() != jobId
                }
            } catch (e: Exception) {
                Log.w(TAG, "SubSync verify error", e)
                SubSyncEngine.Result("ERROR", e.message ?: "verify failed")
            }
            if (destroyed.get() || activeJobId.get() != jobId || res.status == "CANCELLED") return@execute
            sendReply(target, "assist-sub-reply", reqId, res.status, res.payload)
        }
    }

    private fun handleSubDownload(reqId: String, args: Array<String>) {
        // args: [assist-sub-download, reqId, targetScript, videoPath, lang]
        if (args.size < 5) return
        val target = args[2]
        val videoPath = args[3]
        val lang = args[4]
        val jobId = activeJobId.get()

        analysisExecutor.execute {
            waitForFirstFrame(jobId)
            if (destroyed.get() || activeJobId.get() != jobId) return@execute
            val res = try {
                SubSyncEngine.download(appContext, configDir, cache, videoPath, lang, jobId) {
                    destroyed.get() || activeJobId.get() != jobId
                }
            } catch (e: Exception) {
                Log.w(TAG, "SubSync download error", e)
                SubSyncEngine.Result("ERROR", e.message ?: "download failed")
            }
            if (destroyed.get() || activeJobId.get() != jobId || res.status == "CANCELLED") return@execute
            sendReply(target, "assist-sub-reply", reqId, res.status, res.payload)
        }
    }

    private fun waitForFirstFrame(jobId: Long) {
        val deadline = System.currentTimeMillis() + 800L
        while (!firstFrameReady.get() && !destroyed.get() && activeJobId.get() == jobId && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(25L)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun sendReply(targetScript: String, replyEvent: String, reqId: String, status: String, payload: String) {
        try {
            MPVLib.command(arrayOf("script-message-to", targetScript, replyEvent, reqId, status, payload))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to deliver reply $replyEvent to $targetScript", e)
        }
    }

    companion object {
        private const val TAG = "mpv-lean-assist"
    }
}
