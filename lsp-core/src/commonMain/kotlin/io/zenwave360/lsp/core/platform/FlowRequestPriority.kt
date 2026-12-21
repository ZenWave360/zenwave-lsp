package io.zenwave360.lsp.core.platform

import kotlinx.coroutines.delay

/**
 * Lets the requests about a flow be answered before the part of its check that takes seconds, the walk. On a server with one thread
 * a walk that starts first holds every answer back, and a client asks a little after the edit and one request after the other.
 */
internal class FlowRequestPriority {
    private val lock = PlatformReadWriteLock()
    private var running = 0

    /** Goes up when a request starts and when it ends. */
    private var changes = 0

    /** [changes] when the last check of each document that went ahead began to wait. */
    private val waited = mutableMapOf<String, Int>()

    suspend fun <T> answering(block: suspend () -> T): T {
        lock.write { running++; changes++ }
        try {
            return block()
        } finally {
            lock.write { running--; changes++ }
        }
    }

    /**
     * Waits until no request runs and none came for a while. The first one is given longer when [uri] was just opened, or when some
     * came since its last check, as they come again after each edit. False as soon as the check is not [wanted] any more.
     */
    suspend fun awaitAnswers(uri: String, wanted: () -> Boolean): Boolean {
        val began = lock.read { changes }
        val expected = lock.read { waited[uri]?.let { began > it } ?: true }
        var seen = began
        var asked = false
        var quiet = 0
        var waits = 0
        while (waits++ < MAX_WAITS) {
            delay(WAIT_MS)
            if (!wanted()) return false
            val (busy, now) = lock.read { (running > 0) to changes }
            if (busy || now != seen) {
                asked = true
                quiet = 0
                seen = now
            } else {
                quiet++
            }
            if (quiet >= (if (asked) BETWEEN_REQUESTS else if (expected) FIRST_REQUEST else 1)) break
        }
        lock.write { waited[uri] = began }
        return true
    }

    fun forget(uri: String) {
        lock.write { waited.remove(uri) }
    }

    private companion object {
        const val WAIT_MS = 50L

        /** Quiet waits that end a round of requests, and those given to a client that asks after its own pause in typing. */
        const val BETWEEN_REQUESTS = 5
        const val FIRST_REQUEST = 10

        /** A client that never stops asking does not leave the document unchecked. */
        const val MAX_WAITS = 200
    }
}
