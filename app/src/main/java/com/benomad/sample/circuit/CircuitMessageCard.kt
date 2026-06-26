package com.benomad.sample.circuit

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.benomad.sample.ui.theme.SampleCardElevation
import com.benomad.sample.ui.theme.SampleCardShape

/**
 * A small card showing the message attached to the circuit waypoint the driver just reached
 * (CircuitNav, fed from the circuit file's per-waypoint `message`).
 *
 * It is positioned by the guidance screen — below the maneuver card in portrait, to the right of it
 * at the top in landscape — and auto-dismissed after a few seconds. Coloured with the primary
 * container so it reads as a distinct notification rather than another white guidance card.
 */
@Composable
fun CircuitMessageCard(message: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = SampleCardShape,
        shadowElevation = SampleCardElevation,
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}
