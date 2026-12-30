package com.github.aljge.tensorspeak

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

/** Drives [EngineCache], the Android-free logic behind [EngineRepository]. */
class EngineRepositoryTest {

    private val cache = EngineCache()
    private val opened = mutableListOf<FakeEngine>()

    private val twoThreads = RuntimeConfig(intraOpThreads = 2)
    private val fourThreads = RuntimeConfig(intraOpThreads = 4)

    private suspend fun acquire(
        variant: ModelVariant = ModelVariant.MICRO,
        config: RuntimeConfig = twoThreads,
    ): FakeEngine = cache.acquire(variant, config) {
        FakeEngine(variant, config).also { opened.add(it) }
    } as FakeEngine

    @Test
    fun `same variant and config share one instance`() = runTest {
        val first = acquire()
        val second = acquire(config = twoThreads.copy())

        assertSame(first, second)
        assertEquals(1, opened.size)
        assertEquals(0, first.closeCount)
    }

    @Test
    fun `shared engine closes only on the last release`() = runTest {
        val engine = acquire()
        acquire()

        cache.release(engine)
        assertEquals(0, engine.closeCount)
        assertSame(engine, acquire())

        cache.release(engine)
        assertEquals(0, engine.closeCount)
        cache.release(engine)
        assertEquals(1, engine.closeCount)

        assertNotSame(engine, acquire())
        assertEquals(2, opened.size)
    }

    @Test
    fun `switching variant keeps the old engine open until its last holder releases it`() = runTest {
        val micro = acquire(ModelVariant.MICRO)
        acquire(ModelVariant.MICRO)
        val nano = acquire(ModelVariant.NANO)

        cache.release(micro)
        assertEquals(0, micro.closeCount)
        cache.release(micro)
        assertEquals(1, micro.closeCount)

        assertEquals(0, nano.closeCount)
        assertSame(nano, acquire(ModelVariant.NANO))
    }

    @Test
    fun `sole holder switching never has two engines open`() = runTest {
        val micro = acquire(ModelVariant.MICRO)
        cache.release(micro)
        assertEquals(1, micro.closeCount)

        assertEquals(0, acquire(ModelVariant.NANO).closeCount)
    }

    @Test
    fun `changed config opens a separate engine`() = runTest {
        val old = acquire(config = twoThreads)
        val new = acquire(config = fourThreads)

        assertNotSame(old, new)
        assertEquals(fourThreads, new.runtimeConfig)
        assertEquals(0, old.closeCount)
        cache.release(old)
        assertEquals(1, old.closeCount)
        assertEquals(0, new.closeCount)
    }

    @Test
    fun `switching back reuses an engine that is still held`() = runTest {
        val micro = acquire(ModelVariant.MICRO)
        acquire(ModelVariant.NANO)

        assertSame(micro, acquire(ModelVariant.MICRO))
        assertEquals(2, opened.size)
    }

    @Test
    fun `releasing a closed engine does nothing`() = runTest {
        val micro = acquire(ModelVariant.MICRO)
        val nano = acquire(ModelVariant.NANO)

        cache.release(micro)
        cache.release(micro)

        assertEquals(1, micro.closeCount)
        assertEquals(0, nano.closeCount)
    }

    @Test
    fun `failed open leaves held engines and the cache usable`() = runTest {
        val micro = acquire(ModelVariant.MICRO)
        val failure = IllegalStateException("model pack missing")
        try {
            cache.acquire(ModelVariant.NANO, twoThreads) { throw failure }
            fail("expected the opener's exception")
        } catch (error: IllegalStateException) {
            // Coroutines may rethrow a copy with a recovered stack trace.
            assertEquals(failure.message, error.message)
        }

        assertEquals(0, micro.closeCount)
        val nano = acquire(ModelVariant.NANO)
        cache.release(nano)
        assertEquals(1, nano.closeCount)
    }

    @Test
    fun `engine opened for a cancelled caller is closed`() = runTest {
        val opening = CompletableDeferred<Unit>()
        val finishOpening = CompletableDeferred<Unit>()
        val engine = FakeEngine(ModelVariant.MICRO, twoThreads)
        val caller = launch {
            cache.acquire(ModelVariant.MICRO, twoThreads) {
                opening.complete(Unit)
                finishOpening.await()
                engine
            }
        }
        opening.await()
        caller.cancel()
        finishOpening.complete(Unit)
        caller.join()

        assertEquals(1, engine.closeCount)
        assertNotSame(engine, acquire())
    }

    private class FakeEngine(
        override val variant: ModelVariant,
        override val runtimeConfig: RuntimeConfig,
    ) : LocalTtsEngine {
        override val sampleRate: Int = DEFAULT_SAMPLE_RATE_HZ

        var closeCount = 0
            private set

        override suspend fun synthesizeStreaming(
            request: SpeechRequest,
            shouldContinue: () -> Boolean,
            onAudio: (FloatArray) -> Boolean,
        ) = Unit

        override fun requestStop() = Unit

        override fun close() {
            closeCount += 1
        }
    }
}
