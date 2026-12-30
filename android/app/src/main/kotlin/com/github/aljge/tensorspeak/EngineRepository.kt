package com.github.aljge.tensorspeak

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Process-wide, reference-counted [LocalTtsEngine] cache so the settings activity and the system
 * TTS service do not both load the same model.
 */
object EngineRepository {
    private val cache = EngineCache()

    suspend fun acquire(
        context: Context,
        variant: ModelVariant = ModelPreferences.get(context),
        config: RuntimeConfig = ModelPreferences.runtimeConfig(context),
    ): LocalTtsEngine = cache.acquire(variant, config) {
        openLocalEngine(context.applicationContext, variant, config)
    }

    fun acquireBlocking(
        context: Context,
        variant: ModelVariant = ModelPreferences.get(context),
        config: RuntimeConfig = ModelPreferences.runtimeConfig(context),
    ): LocalTtsEngine = runBlocking { acquire(context, variant, config) }

    suspend fun release(instance: LocalTtsEngine) = cache.release(instance)

    fun releaseBlocking(instance: LocalTtsEngine) = runBlocking { release(instance) }
}

/**
 * The cache behind [EngineRepository], free of Android types so it can be tested on the JVM.
 *
 * Every acquire must be paired with one release. An engine closes when its last holder lets
 * go, so switching models never closes one somebody is still using. The cost is that two
 * models are loaded while different holders want different ones.
 */
internal class EngineCache {
    private class Entry(
        val engine: LocalTtsEngine,
        val variant: ModelVariant,
        val config: RuntimeConfig,
    ) {
        var holders = 1
    }

    private val mutex = Mutex()
    private val entries = mutableListOf<Entry>()

    /**
     * [open] runs only when no loaded engine matches. If the caller is cancelled while it
     * runs, the engine is released again rather than leaked.
     */
    suspend fun acquire(
        variant: ModelVariant,
        config: RuntimeConfig,
        open: suspend () -> LocalTtsEngine,
    ): LocalTtsEngine {
        var acquired: LocalTtsEngine? = null
        try {
            return exclusively {
                val entry = entries.firstOrNull { it.variant == variant && it.config == config }
                    ?.also { it.holders += 1 }
                    ?: Entry(open(), variant, config).also { entries.add(it) }
                entry.engine.also { acquired = it }
            }
        } catch (error: CancellationException) {
            acquired?.let { release(it) }
            throw error
        }
    }

    /** Releasing an engine that is already closed does nothing. */
    suspend fun release(instance: LocalTtsEngine): Unit = exclusively {
        val entry = entries.firstOrNull { it.engine === instance } ?: return@exclusively
        entry.holders -= 1
        if (entry.holders == 0) {
            entries.remove(entry)
            instance.close()
        }
    }

    /**
     * Runs off the caller's thread, so a main thread blocked in `releaseBlocking` cannot
     * deadlock with an acquire started from it, and to completion, so counts stay correct
     * when the caller is cancelled.
     */
    private suspend fun <T> exclusively(block: suspend () -> T): T =
        withContext(NonCancellable + Dispatchers.Default) { mutex.withLock { block() } }
}
