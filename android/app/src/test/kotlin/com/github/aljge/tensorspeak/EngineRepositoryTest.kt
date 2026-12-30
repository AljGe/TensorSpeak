package com.github.aljge.tensorspeak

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
    fun `changed variant closes the held engine before opening the new one`() = runTest {
        val micro = acquire(ModelVariant.MICRO)
        acquire(ModelVariant.MICRO)

        var closesWhenOpened = -1
        val nano = cache.acquire(ModelVariant.NANO, twoThreads) {
            closesWhenOpened = micro.closeCount
            FakeEngine(ModelVariant.NANO, twoThreads)
        } as FakeEngine

        assertEquals(1, closesWhenOpened)
        assertEquals(1, micro.closeCount)
        assertNotSame(micro, nano)
        assertEquals(0, nano.closeCount)

        // The two micro holders must not carry over to the new engine.
        cache.release(nano)
        assertEquals(1, nano.closeCount)
    }

    @Test
    fun `changed config reopens and closes the old engine`() = runTest {
        val old = acquire(config = twoThreads)
        val new = acquire(config = fourThreads)

        assertNotSame(old, new)
        assertEquals(fourThreads, new.runtimeConfig)
        assertEquals(1, old.closeCount)
        assertEquals(0, new.closeCount)
    }

    @Test
    fun `releasing a stale instance closes it and leaves the current one open`() = runTest {
        val stale = acquire(ModelVariant.MICRO)
        val current = acquire(ModelVariant.NANO)
        val closesBefore = stale.closeCount

        cache.release(stale)

        assertEquals(closesBefore + 1, stale.closeCount)
        assertEquals(0, current.closeCount)
        assertSame(current, acquire(ModelVariant.NANO))
    }

    @Test
    fun `failed open leaves the cache usable`() = runTest {
        val old = acquire(ModelVariant.MICRO)
        val failure = IllegalStateException("model pack missing")
        try {
            cache.acquire(ModelVariant.NANO, twoThreads) { throw failure }
            fail("expected the opener's exception")
        } catch (error: IllegalStateException) {
            assertSame(failure, error)
        }
        assertEquals(1, old.closeCount)

        val next = acquire(ModelVariant.NANO)
        assertEquals(0, next.closeCount)
        cache.release(next)
        assertEquals(1, next.closeCount)
        assertEquals(1, old.closeCount)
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
