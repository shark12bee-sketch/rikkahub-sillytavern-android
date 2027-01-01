package me.rerere.rikkahub.listen

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Treat all hosted and proxied accounts as one conservative shared channel.
// Main chats retain their normal concurrency with each other.
internal class ListenLane {
    private val serial = Mutex()
    private var foreground = 0
    private var companionBusy = false
    private var changed = CompletableDeferred<Unit>()

    private fun signal() {
        val old = changed
        changed = CompletableDeferred()
        old.complete(Unit)
    }

    suspend fun <T> main(block: suspend () -> T): T {
        synchronized(this) { foreground++ }
        try {
            while (true) {
                val wait = synchronized(this) { if (companionBusy) changed else null } ?: break
                wait.await()
            }
            return block()
        } finally { synchronized(this) { foreground--; signal() } }
    }

    suspend fun <T> secondary(block: suspend () -> T): T = serial.withLock {
        while (true) {
            val wait = synchronized(this) {
                if (foreground == 0) { companionBusy = true; null } else changed
            } ?: break
            wait.await()
        }
        try { block() } finally { synchronized(this) { companionBusy = false; signal() } }
    }
}

internal val listeningLane = ListenLane()
internal fun <T> Flow<T>.mainChatPriority(): Flow<T> = flow {
    listeningLane.main { emitAll(this@mainChatPriority) }
}
