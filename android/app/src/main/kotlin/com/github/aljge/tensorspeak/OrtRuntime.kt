package com.github.aljge.tensorspeak

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.util.Log
import java.util.EnumSet

/**
 * Which ONNX Runtime execution provider to build the sessions on.
 *
 * [CPU] is the default because it measured *faster* than XNNPACK on every case of
 * `SynthesisBenchmark` - see the note on [OrtRuntime.sessionOptions]. [XNNPACK] and [NNAPI] stay
 * selectable so the comparison can be re-run when the runtime or the hardware changes.
 */
enum class OrtProvider { CPU, XNNPACK, NNAPI }

/** ONNX Runtime setup shared by every engine that runs on it. */
object OrtRuntime {
    private const val TAG = "OrtRuntime"

    @Volatile
    private var globalPoolConfigured = false

    /**
     * Session options for one graph.
     *
     * The default CPU provider is not a placeholder - it is the measured winner.
     * `decode.onnx` is a convolution stack, which reads like XNNPACK's home ground, but
     * on a Pixel 9a (8 cores, ORT 1.27) XNNPACK was slower on every case:
     *
     *   micro  short 1194 vs 603 ms   sentence 3344 vs 1853 ms   long 25899 vs 18354 ms
     *   nano   short  534 vs 364 ms   sentence 1708 vs 1154 ms   long 18917 vs 10574 ms
     *
     * The likely reason is that the ORT CPU provider already parallelizes these convs
     * across all four threads, whereas XNNPACK takes a large share of the graph into a
     * partition that ORT then cannot thread as well - plus per-partition transfer cost.
     * Re-run `SynthesisBenchmark` before changing this back.
     *
     * With XNNPACK the session's own intra-op pool is pinned to a single thread and the
     * thread budget handed to XNNPACK instead, per ORT's guidance.
     *
     * NNAPI is experimental: VITS 1-D conv / ConvTranspose often fragment onto CPU and
     * can lose. Keep it behind the benchmark gate.
     */
    fun sessionOptions(
        config: RuntimeConfig,
        profilePath: String?,
    ): OrtSession.SessionOptions {
        val threads = config.intraOpThreads
        return OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            when (config.provider) {
                OrtProvider.XNNPACK -> {
                    val xnnThreads = if (threads <= 0) defaultCpuThreads() else threads
                    addXnnpack(mapOf("intra_op_num_threads" to xnnThreads.toString()))
                    setIntraOpNumThreads(1)
                }
                OrtProvider.NNAPI -> {
                    // Prefer accelerator partitions; fall back to ORT CPU for the rest.
                    addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED))
                    if (threads > 0) setIntraOpNumThreads(threads)
                }
                OrtProvider.CPU -> {
                    if (threads > 0) setIntraOpNumThreads(threads)
                }
            }
            if (config.useGlobalThreadPool && globalPoolConfigured) {
                disablePerSessionThreads()
            }
            config.allowSpinning?.let { spinning ->
                addConfigEntry("session.intra_op.allow_spinning", if (spinning) "1" else "0")
            }
            if (config.enableProfiling && profilePath != null) {
                enableProfiling(profilePath)
            }
        }
    }

    fun defaultCpuThreads(): Int = Runtime.getRuntime().availableProcessors().coerceAtMost(4)

    fun environmentFor(config: RuntimeConfig): OrtEnvironment {
        if (config.useGlobalThreadPool && !globalPoolConfigured) {
            val threads = if (config.intraOpThreads > 0) {
                config.intraOpThreads
            } else {
                defaultCpuThreads()
            }
            return try {
                OrtEnvironment.ThreadingOptions().use { threading ->
                    threading.setGlobalIntraOpNumThreads(threads)
                    threading.setGlobalInterOpNumThreads(1)
                    config.allowSpinning?.let { threading.setGlobalSpinControl(it) }
                    globalPoolConfigured = true
                    OrtEnvironment.getEnvironment(
                        OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING,
                        "tensorspeak",
                        threading,
                    )
                }
            } catch (error: Exception) {
                // Environment already exists without a global pool - fall back.
                Log.w(TAG, "global ORT thread pool unavailable: ${error.message}")
                OrtEnvironment.getEnvironment()
            }
        }
        return OrtEnvironment.getEnvironment()
    }
}
