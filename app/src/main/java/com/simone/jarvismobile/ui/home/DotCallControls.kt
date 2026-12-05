package com.simone.jarvismobile.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.simone.jarvismobile.core.state.ConversationState

/** The chat's visible controls for the existing voice session, not a second audio engine. */
@Composable
internal fun DotCallControls(
    state: ConversationState,
    callActive: Boolean,
    canStart: Boolean,
    onStart: () -> Unit,
    onInterrupt: () -> Unit,
    onEnd: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (callActive) {
            when (state) {
                ConversationState.Listening -> Text("In ascolto", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                ConversationState.Speaking -> TextButton(onClick = onInterrupt) { Text("Interrompi e parla") }
                else -> Text("Chiamata in corso", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            }
            TextButton(onClick = onEnd) { Text("Chiudi chiamata") }
        } else {
            TextButton(onClick = onStart, enabled = canStart) { Text("Chiamata DOT") }
        }
    }
}
