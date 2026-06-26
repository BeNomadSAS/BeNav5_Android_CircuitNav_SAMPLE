package com.benomad.sample.circuit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.benomad.msdk.mapping.MapState
import com.benomad.msdk.mapping.MapView
import com.benomad.msdk.navigation.circuit.CircuitNavigationState
import com.benomad.sample.R
import com.benomad.sample.guidance.NavigationController
import com.benomad.sample.map.DestinationMarkerManager
import com.benomad.sample.ui.components.CircularIconButton
import com.benomad.sample.ui.theme.SampleCardElevation
import com.benomad.sample.ui.theme.SampleCardShape
import kotlinx.coroutines.delay

/**
 * The circuit-specific guidance UI, overlaid on the shared [com.benomad.sample.guidance.GuidanceScreen]
 * while a circuit runs. It is the only circuit touch-point in the guidance screen (one gated call),
 * and it reads/drives everything through [CircuitController.circuitState] + its actions:
 *
 * - **Progress pill** — the live circuit percentage, or a tappable "Join at X%" when the engine
 *   reports the driver can rejoin during free drive ([CircuitController.joinCircuit]). Tapping it
 *   otherwise opens the menu.
 * - **Free-drive menu** — opens automatically when the driver leaves the circuit in REROUTE mode
 *   (and on a pill tap), auto-dismissing after [CircuitController.menuTimeoutMs]. Offers **Free
 *   drive** ([CircuitController.enableFreeDrive]) and **New position** (the restart cursor). A bare
 *   "Reroute" item is intentionally omitted — in REROUTE mode the engine already reroutes automatically.
 * - **Restart-from-position cursor** — `−` / `+` step a candidate along the circuit, a POI marks it
 *   on the map (camera follows), and ✓ restarts from there ([CircuitController.confirmRestart]).
 *
 * @param mapView the guidance map (may be null until ready) — used to mark + frame the restart point.
 */
@Composable
fun CircuitGuidanceOverlay(
    controller: CircuitController,
    navigationController: NavigationController,
    mapView: MapView?,
    modifier: Modifier = Modifier,
) {
    val state by controller.circuitState.collectAsStateWithLifecycle()

    // Auto-dismiss the free-drive menu after the configured timeout. Only when the timeout is
    // positive: with reroutePopupTimeoutMs == 0 the on-leave menu is skipped entirely (handled in the
    // controller) and a manually pill-opened menu stays until the user acts — never an instant close.
    LaunchedEffect(state.menuVisible) {
        if (state.menuVisible && controller.menuTimeoutMs > 0L) {
            delay(controller.menuTimeoutMs)
            controller.dismissMenu()
        }
    }

    // Restart cursor ↔ map. The cursor OWNS the camera while choosing: switch to FREE mode, restore
    // 3D follow on exit. This is intentionally not routed through GuidanceViewModel.isFollowing — the
    // guidance re-center button stays hidden during the restart (the cursor's − / + frame the
    // candidate instead), and follow is restored here and in the DisposableEffect below. The marker
    // lives in a dedicated DestinationMarkerManager so it never touches the route feature's markers.
    val restartMarkers = remember { DestinationMarkerManager() }
    LaunchedEffect(state.restartActive) {
        if (state.restartActive) {
            navigationController.disableFollow()
        } else {
            navigationController.enableFollow()
            // mapView is non-null whenever a marker was placed (the map was already showing it).
            mapView?.let { restartMarkers.clearDestination(it) }
        }
    }
    // Safety net: if the overlay leaves the tree mid-restart (e.g. the session is stopped from the
    // cursor), restore follow and clear the marker — the per-state effect above only runs while the
    // overlay is composed. enableFollow() is a no-op when already following.
    DisposableEffect(Unit) {
        onDispose {
            navigationController.enableFollow()
            mapView?.let { restartMarkers.clearDestination(it) }
        }
    }
    // Move the marker + camera whenever the candidate changes (or the map becomes ready).
    LaunchedEffect(state.restartActive, state.joinAtPercent, mapView) {
        val view = mapView
        if (state.restartActive && view != null) {
            controller.restartCandidatePosition()?.let { position ->
                restartMarkers.attach(view)
                restartMarkers.showDestination(view, position)
                view.updateMapState(
                    MapState(center = position, tilt = 0.0, zoomLevel = view.zoomLevel, orientation = 0.0),
                )
            }
        }
    }

    Box(modifier = modifier) {
        // Pill / restart cursor at the bottom-left, just above the bottom route-info (ETA) bar.
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .safeDrawingPadding()
                .padding(start = 12.dp, bottom = ROUTE_INFO_BAR_CLEARANCE),
        ) {
            if (state.restartActive) {
                RestartCursor(
                    candidatePercent = state.joinAtPercent,
                    onBackward = { controller.nudgeRestart(forward = false) },
                    onForward = { controller.nudgeRestart(forward = true) },
                    onConfirm = controller::confirmRestart,
                    onCancel = controller::cancelRestart,
                )
            } else {
                CircuitPill(
                    currentPercent = state.currentPercent,
                    joinAtPercent = state.joinAtPercent,
                    onClick = {
                        if (state.joinAtPercent != null) controller.joinCircuit() else controller.openMenu()
                    },
                )
            }
        }

        if (state.menuVisible) {
            CircuitMenu(
                // Free drive is only meaningful once off the circuit and being rerouted back to it.
                // navState may still read ON_CIRCUIT for one tick after leaving, so the item can be
                // briefly disabled when the menu first opens; the next onNavigationProgressChanged tick
                // (circuitProgressListener) updates navState to ROUTING_TO_CIRCUIT and enables it.
                freeDriveEnabled = state.navState == CircuitNavigationState.ROUTING_TO_CIRCUIT,
                onFreeDrive = controller::enableFreeDrive,
                onNewPosition = controller::startRestart,
                onDismiss = controller::dismissMenu,
            )
        }
    }
}

/** Elevated pill showing the live circuit percentage, or a tappable "Join at X%". */
@Composable
private fun CircuitPill(currentPercent: Double?, joinAtPercent: Double?, onClick: () -> Unit) {
    val text = when {
        joinAtPercent != null -> stringResource(R.string.circuit_join_at, joinAtPercent)
        currentPercent != null -> stringResource(R.string.circuit_percent, currentPercent)
        else -> "- -"
    }
    // Spell out the action for screen readers — the pill does two different things by state (join vs
    // open the menu), which the bare "%" / "Join at %" label alone doesn't convey.
    val description = when {
        joinAtPercent != null -> stringResource(R.string.circuit_pill_join_action, joinAtPercent)
        currentPercent != null -> stringResource(R.string.circuit_pill_menu_action, currentPercent)
        else -> stringResource(R.string.circuit_pill_idle_action)
    }
    ElevatedButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = description }) {
        Text(text = text, color = MaterialTheme.colorScheme.inverseSurface)
    }
}

/** `−` / `+` to step the restart candidate, the candidate %, then ✓ confirm / ✗ cancel. */
@Composable
private fun RestartCursor(
    candidatePercent: Double?,
    onBackward: () -> Unit,
    onForward: () -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    Surface(shape = SampleCardShape, shadowElevation = SampleCardElevation, tonalElevation = 3.dp) {
        Row(
            modifier = Modifier.padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircularIconButton(Icons.Filled.Remove, stringResource(R.string.circuit_restart_backward), onBackward)
            Text(
                text = candidatePercent?.let { stringResource(R.string.circuit_percent, it) } ?: "- -",
                style = MaterialTheme.typography.titleMedium,
            )
            CircularIconButton(Icons.Filled.Add, stringResource(R.string.circuit_restart_forward), onForward)
            CircularIconButton(Icons.Filled.Check, stringResource(R.string.circuit_restart_confirm), onConfirm)
            CircularIconButton(Icons.Filled.Close, stringResource(R.string.circuit_restart_cancel), onCancel)
        }
    }
}

/** Free-drive menu shown when off the circuit: Free drive / New position. */
@Composable
private fun CircuitMenu(
    freeDriveEnabled: Boolean,
    onFreeDrive: () -> Unit,
    onNewPosition: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = SampleCardShape, tonalElevation = 3.dp) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = stringResource(R.string.circuit_menu_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = onFreeDrive,
                    enabled = freeDriveEnabled,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.circuit_free_drive))
                }
                Spacer(Modifier.height(8.dp))
                Button(onClick = onNewPosition, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.circuit_new_position))
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.circuit_menu_dismiss))
                }
            }
        }
    }
}

// Clearance that lifts the pill/cursor just above the bottom route-info (ETA) bar. The bar height is
// fairly stable (stop button + duration + ETA/distance), so this is a pragmatic value for a reference
// sample — measure the bar (e.g. onGloballyPositioned) if you need it exact.
private val ROUTE_INFO_BAR_CLEARANCE = 80.dp
