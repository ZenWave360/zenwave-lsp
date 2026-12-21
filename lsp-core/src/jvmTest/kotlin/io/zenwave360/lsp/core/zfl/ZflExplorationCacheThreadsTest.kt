package io.zenwave360.lsp.core.zfl

import io.zenwave360.language.zfl.explore.ZflExploration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class ZflExplorationCacheThreadsTest {

    @Test
    fun aRequestThatComesWhileTheDiagnosticsExploreWaitsForThatExploration() {
        val cache = ZflExplorationCache()
        val key = ZflExplorationCache.key(ZflCheckInputs("file:///f.zfl", 1, "flow F {}", emptyMap()), "F", null, null)
        val computed = AtomicInteger()
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val threads = Executors.newFixedThreadPool(2)
        try {
            val explore = {
                cache.getOrPut(key) {
                    computed.incrementAndGet()
                    started.countDown()
                    finish.await()
                    ZflExploration("F", null, emptyList(), emptyMap(), emptyList())
                }
            }
            val first: Future<ZflExploration> = threads.submit(explore)
            started.await()
            val second: Future<ZflExploration> = threads.submit(explore)
            finish.countDown()

            assertSame(first.get(), second.get())
            assertEquals(1, computed.get())
        } finally {
            finish.countDown()
            threads.shutdownNow()
        }
    }
}
