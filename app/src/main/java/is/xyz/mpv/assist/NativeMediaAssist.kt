package `is`.xyz.mpv.assist

internal object NativeMediaAssist {
    @JvmStatic
    external fun nativeSetActiveJob(jobId: Long)

    @JvmStatic
    external fun nativeProbeDuration(fd: Int, jobId: Long): Double

    @JvmStatic
    external fun nativeFingerprintAudio(
        fd: Int,
        startSec: Double,
        lengthSec: Double,
        jobId: Long
    ): IntArray?

    @JvmStatic
    external fun nativeExtractSubReferenceWindows(
        fd: Int,
        langCodes: Array<String>,
        jobId: Long
    ): Array<DoubleArray>?

    @JvmStatic
    external fun nativeExtractEmbeddedSubCues(
        fd: Int,
        streamIndex: Int,
        winStartSec: Double,
        winEndSec: Double,
        jobId: Long
    ): DoubleArray?
}
