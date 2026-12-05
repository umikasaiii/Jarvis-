package com.simone.jarvismobile.ui.home

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.simone.jarvismobile.core.state.ConversationState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DotCallControlsInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun startInterruptAndEndAreSeparateControls() {
        val state = mutableStateOf<ConversationState>(ConversationState.Idle)
        val actions = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                DotCallControls(
                    state = state.value,
                    callActive = state.value != ConversationState.Idle,
                    canStart = true,
                    onStart = { actions += "start"; state.value = ConversationState.Listening },
                    onInterrupt = { actions += "interrupt"; state.value = ConversationState.Listening },
                    onEnd = { actions += "end"; state.value = ConversationState.Idle },
                )
            }
        }
        compose.onNodeWithText("Chiamata DOT").performClick()
        compose.onNodeWithText("In ascolto").assertExists()
        compose.onNodeWithText("Interrompi e parla").assertDoesNotExist()
        compose.runOnIdle { state.value = ConversationState.Speaking }
        compose.onNodeWithText("Interrompi e parla").performClick()
        compose.onNodeWithText("Chiudi chiamata").performClick()
        compose.onNodeWithText("Chiamata DOT").assertExists()
        compose.runOnIdle { assertEquals(listOf("start", "interrupt", "end"), actions) }
    }

    @Test fun busyTextChatCannotStartAnotherSession() {
        compose.setContent {
            MaterialTheme {
                DotCallControls(ConversationState.Idle, false, false,
                    onStart = { error("Busy chat cannot start a call") }, onInterrupt = {}, onEnd = {})
            }
        }
        compose.onNodeWithText("Chiamata DOT").assertIsNotEnabled()
    }
}
