package com.simone.jarvismobile.core.tools

import java.util.concurrent.atomic.AtomicReference

sealed interface PendingToolDecision<out T> {
    data object None : PendingToolDecision<Nothing>
    data object Expired : PendingToolDecision<Nothing>
    data class Current<T>(val action: T) : PendingToolDecision<T>
}

/** A one-use prompt for a specific action. ToolRunner still owns execution policy. */
class PendingToolConfirmation<T>(private val elapsedMs: () -> Long) {
    private data class Offer<T>(val action: T, val timeMs: Long)
    private val pending = AtomicReference<Offer<T>?>(null)

    val hasOffer: Boolean get() = pending.get() != null

    fun offer(action: T) {
        pending.set(Offer(action, elapsedMs()))
    }

    fun clear() { pending.set(null) }

    fun take(): PendingToolDecision<T> {
        val offer = pending.getAndSet(null) ?: return PendingToolDecision.None
        val age = elapsedMs() - offer.timeMs
        if (age !in 0L..SlotAnswerPolicy.TTL_MS) return PendingToolDecision.Expired
        return PendingToolDecision.Current(offer.action)
    }
}
