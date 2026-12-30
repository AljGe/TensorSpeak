package com.github.aljge.tensorspeak

import android.content.Context
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
 * Holds one engine at a time: acquiring a different variant or config closes the current one
 * even if it still has holders.
 */
internal class EngineCache {
    private val mutex = Mutex()
    private var engine: LocalTtsEngine? = null
    private var holders = 0
    private var runtimeConfig: RuntimeConfig = RuntimeConfig.DEFAULT

    /** [open] runs only on a miss, after the previous engine has been closed. */
    suspend fun acquire(
        variant: ModelVariant,
        config: RuntimeConfig,
        open: suspend () -> LocalTtsEngine,
    ): LocalTtsEngine = mutex.withLock {
        val current = engine
        if (current != null &&
            current.variant == variant &&
            runtimeConfig == config
        ) {
            holders += 1
            return current
        }
        current?.close()
        engine = null
        holders = 0
        runtimeConfig = config
        val created = open()
        engine = created
        holders = 1
        created
    }

    suspend fun release(instance: LocalTtsEngine): Unit = mutex.withLock {
        if (engine !== instance) {
            instance.close()
            return
        }
        holders = (holders - 1).coerceAtLeast(0)
        if (holders == 0) {
            engine?.close()
            engine = null
        }
    }
}
