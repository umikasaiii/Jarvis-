package com.simone.jarvismobile.core.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SelectiveTurnStopTest {
    private val ledger = TurnLedger()
    private val output = mutableListOf<Pair<String?, String>>()
    private val runner = ChatTurnRunner(Mutex(), ledger, ChatSink { user, text, id ->
        if (!user) output += id to text
    }, { 1L })

    @Test fun stoppingWaitingTaskDoesNotCancelTheRunningRemoteRequest() = runTest {
        val remote = CompletableDeferred<String>()
        val cancelled = mutableListOf<String>()
        val first = async { runner.run("first", 1, "one") { remote.await() } }
        val pending = async { runner.run("pending", 2, "two") { error("stopped before start") } }
        runCurrent()

        runner.stop("pending") { cancelled += "request-first" }
        remote.complete("answer-one")
        assertEquals(TurnResult.Answered("answer-one"), first.await())
        assertEquals(TurnResult.Discarded(TurnLedger.Reason.STOPPED), pending.await())
        assertTrue(cancelled.isEmpty())
        assertEquals(listOf<Pair<String?, String>>("first" to "answer-one"), output)
    }

    @Test fun stoppingRunningTaskCutsOnlyThatRequestAndRejectsItsLateReply() = runTest {
        val late = CompletableDeferred<String>()
        val cancelled = mutableListOf<String>()
        var activeRequest: String? = null
        var interrupted = false
        val first = async {
            runner.run("first", 1, "one") {
                activeRequest = "request-first"
                try {
                    awaitCancellation()
                } finally {
                    interrupted = true
                    // A transport callback can still complete after stop. Keep the next turn waiting while it unwinds.
                    withContext(NonCancellable) { late.await() }
                    activeRequest = null
                }
            }
        }
        val next = async {
            runner.run("next", 2, "two") {
                activeRequest = "request-next"
                "answer-two"
            }
        }
        runCurrent()

        runner.stop("first") { activeRequest?.let(cancelled::add) }
        runner.stop("first") { activeRequest?.let(cancelled::add) }
        runCurrent()
        val wasInterruptedBeforeLateReply = interrupted
        // Also terminate a legacy implementation so the regression fails instead of timing out.
        if (!interrupted) first.cancel()
        late.complete("late-first")
        runCurrent()
        assertTrue(wasInterruptedBeforeLateReply)
        assertEquals(TurnResult.Discarded(TurnLedger.Reason.STOPPED), first.await())
        assertEquals(TurnResult.Answered("answer-two"), next.await())
        runner.stop("first") { activeRequest?.let(cancelled::add) }
        assertEquals(listOf("request-first"), cancelled)
        assertEquals(listOf<Pair<String?, String>>("next" to "answer-two"), output)
    }

    @Test fun aNonCooperativeAnswerStillCannotBePublishedAfterStop() = runTest {
        val late = CompletableDeferred<String>()
        val first = async {
            runner.run("first", 1, "one") { withContext(NonCancellable) { late.await() } }
        }
        runCurrent()
        runner.stop("first") {}
        late.complete("late-first")
        assertEquals(TurnResult.Discarded(TurnLedger.Reason.STOPPED), first.await())
        assertTrue(output.isEmpty())
    }
}
