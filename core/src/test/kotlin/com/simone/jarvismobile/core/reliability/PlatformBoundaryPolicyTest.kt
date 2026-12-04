package com.simone.jarvismobile.core.reliability

import com.simone.jarvismobile.core.state.ConversationState
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlatformBoundaryPolicyTest {
    @Test fun rearmContinuesAfterAFailureAndATimeout() = runTest {
        val report = RearmRunner(stepTimeoutMs = 10, clock = { 1_000L }).run(
            RearmTrigger.BOOT,
            mapOf(
                RearmStep.AGENDA_REMINDERS to { error("synthetic agenda failure") },
                RearmStep.AUTOMATIONS to { delay(100) },
                RearmStep.PROACTIVE to { },
            ),
        )
        assertEquals(1_000L, report.startedAtMs)
        assertEquals(
            listOf(StepStatus.FAILED, StepStatus.TIMED_OUT, StepStatus.SKIPPED,
                StepStatus.SKIPPED, StepStatus.OK, StepStatus.SKIPPED),
            report.results.map { it.status },
        )
        assertFalse(report.allOk)
        assertFalse("synthetic agenda failure" in report.summary())
    }

    @Test fun startingTranslationStopsCaptureButNotTheAssistantsSpokenConfirmation() {
        assertTrue(MicrophonePolicy.cancelAssistantForTranslator(ConversationState.Listening))
        assertTrue(MicrophonePolicy.cancelAssistantForTranslator(ConversationState.FollowUpWindow))
        assertFalse(MicrophonePolicy.cancelAssistantForTranslator(ConversationState.Speaking))
        assertFalse(MicrophonePolicy.cancelAssistantForTranslator(ConversationState.ExecutingTool))
        assertTrue(MicrophonePolicy.pauseTranslatorForAssistant(translatorActive = true))
    }

    @Test fun duplicateDrivingStartAndFailedServiceRestoreTheOriginalModeExactlyOnce() {
        val lifecycle = DrivingLifecycle("DRIVING")
        assertFalse(lifecycle.requestStop())
        assertTrue(lifecycle.requestStart("NORMAL"))
        assertFalse(lifecycle.requestStart("DRIVING"))
        lifecycle.serviceUp()
        assertTrue(lifecycle.requestStop())
        assertFalse(lifecycle.requestStop())
        assertEquals("NORMAL", lifecycle.serviceDown())
        assertNull(lifecycle.serviceDown())

        assertTrue(lifecycle.requestStart("FOCUS"))
        assertEquals("FOCUS", lifecycle.startFailed())
        assertEquals(DrivingPhase.IDLE, lifecycle.phase)
    }
}
