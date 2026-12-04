package com.simone.jarvismobile.core.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext

/** Where a committed line goes (the app's on-screen/persisted chat). Idempotent per (side, taskId). */
fun interface ChatSink {
    fun append(fromUser: Boolean, text: String, taskId: String?)
}

sealed interface TurnResult {
    data class Answered(val text: String) : TurnResult
    data class Discarded(val reason: TurnLedger.Reason) : TurnResult
}

/**
 * Runs one written turn through the existing session lane. The ledger remains the authority for
 * publication; only the task actually holding that lane owns a generation that can be interrupted.
 */
class ChatTurnRunner(
    private val lane: Mutex,
    private val ledger: TurnLedger,
    private val sink: ChatSink,
    private val engineEpoch: () -> Long,
) {
    private data class Running(val turn: TurnLedger.Turn, val generation: Job)
    private val stopLock = Any()
    private var running: Running? = null

    /** Marks a waiting turn stopped without interrupting the engine of a different running turn. */
    fun stop(taskId: String, onRunning: () -> Unit) = synchronized(stopLock) {
        if (!ledger.stop(taskId)) return@synchronized
        val owner = running?.takeIf { it.turn.taskId == taskId } ?: return@synchronized
        running = null // Repeated Stop cannot signal the engine twice.
        try {
            onRunning()
        } finally {
            owner.generation.cancel()
        }
    }

    suspend fun run(
        taskId: String?,
        orderKey: Long,
        userText: String,
        onStart: () -> Unit = {},
        onTurn: (Long) -> Unit = {},
        onCommitted: (String) -> Unit = {},
        onEnd: () -> Unit = {},
        generate: suspend (String) -> String,
    ): TurnResult {
        val turn = ledger.begin(taskId, orderKey, engineEpoch())
        try {
            return lane.withLock {
                supervisorScope {
                    // Lazy so a stop that wins before activation never starts a request.
                    val generation = async(start = CoroutineStart.LAZY) { generate(userText) }
                    synchronized(stopLock) {
                        val reason = ledger.check(turn)
                        if (reason != null) {
                            generation.cancel()
                            ledger.discard(turn, reason, engineEpoch())
                            return@supervisorScope TurnResult.Discarded(reason)
                        }
                        running = Running(turn, generation)
                    }
                    try {
                        onStart()
                        onTurn(turn.seq)
                        sink.append(true, userText, taskId)
                        val answer = generation.await()
                        synchronized(stopLock) {
                            val reason = ledger.check(turn)
                            if (reason != null) {
                                ledger.discard(turn, reason, engineEpoch())
                                TurnResult.Discarded(reason)
                            } else {
                                sink.append(false, answer, taskId)
                                ledger.commit(turn, engineEpoch())
                                onCommitted(answer)
                                TurnResult.Answered(answer)
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        coroutineContext.ensureActive() // WorkManager/parent cancellation still propagates.
                        val reason = ledger.check(turn) ?: throw cancelled
                        ledger.discard(turn, reason, engineEpoch())
                        TurnResult.Discarded(reason)
                    } finally {
                        synchronized(stopLock) {
                            if (running?.turn === turn) running = null
                        }
                        generation.cancel() // Also releases a lazy child if a callback failed before await().
                        onEnd()
                    }
                }
            }
        } finally {
            ledger.finish(turn)
        }
    }
}
