package com.github.aljge.tensorspeak

import android.content.Context
import java.io.Closeable

/** Fallback when no engine or decoded audio says otherwise. */
const val DEFAULT_SAMPLE_RATE_HZ = 24_000

/** One utterance for a [LocalTtsEngine]. Engines ignore knobs their model does not have. */
data class SpeechRequest(
    val text: String,
    /** 0.5..2.0, 1.0 = the model's natural rate. */
    val speed: Float = 1.0f,
    /** 0.0..1.0 sampling variation; `null` uses the model's default. */
    val variation: Float? = null,
    val seed: Long = 0L,
    val firstChunkLimit: Int = TextChunker.FIRST_CHUNK_LIMIT,
    val chunkLimit: Int = TextChunker.LIMIT,
)

/**
 * An on-device model family, from raw text to audio.
 *
 * Each engine owns its whole frontend (normalization, phonemes, tokens): model families do
 * not share a phoneme inventory, so nothing before the waveform can be assumed common.
 */
interface LocalTtsEngine : Closeable {
    val variant: ModelVariant
    val runtimeConfig: RuntimeConfig

    /** Rate of every array passed to `onAudio`, in Hz. Mono. */
    val sampleRate: Int

    /**
     * Synthesize [request], handing over each piece of audio in order as soon as it exists.
     *
     * @param shouldContinue polled between stages; false abandons the utterance.
     * @param onAudio return false to abandon the utterance.
     */
    suspend fun synthesizeStreaming(
        request: SpeechRequest,
        shouldContinue: () -> Boolean = { true },
        onAudio: (FloatArray) -> Boolean,
    )

    /** Abort in-flight inference. Safe to call from any thread, including when idle. */
    fun requestStop()
}

/** Opens the engine that runs [variant]. New model families are added here. */
suspend fun openLocalEngine(
    context: Context,
    variant: ModelVariant,
    config: RuntimeConfig,
): LocalTtsEngine = InflectEngine.fromAssets(
    context = context,
    variant = variant,
    phonemes = EspeakPhonemeSource(context),
    config = config,
)
