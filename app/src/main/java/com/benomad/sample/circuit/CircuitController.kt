package com.benomad.sample.circuit

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.annotation.MainThread
import com.benomad.msdk.core.carto.TranspMode
import com.benomad.msdk.core.svs.GeoPoint
import com.benomad.msdk.errormanager.Error
import com.benomad.msdk.geocoder.GeoDecoder
import com.benomad.msdk.geocoder.results.MapMatchedPointCallback
import com.benomad.msdk.geocoder.results.MapMatchedPointResult
import com.benomad.msdk.navigation.Navigation
import com.benomad.msdk.navigation.circuit.CircuitNavigation
import com.benomad.msdk.navigation.circuit.CircuitNavigationState
import com.benomad.msdk.navigation.circuit.CircuitOptions
import com.benomad.msdk.navigation.circuit.PercentageInterval
import com.benomad.msdk.navigation.circuit.RerouteMode
import com.benomad.msdk.navigation.listener.ArrivalListener
import com.benomad.msdk.navigation.listener.CircuitNavigationListener
import com.benomad.msdk.navigation.listener.NavigationProgressListener
import com.benomad.msdk.navigation.map.NavigationMapViewMode
import com.benomad.msdk.navigation.progress.CircuitProgress
import com.benomad.msdk.navigation.progress.TrackingProgress
import com.benomad.msdk.planner.Planner
import com.benomad.msdk.planner.RoutePlan
import com.benomad.msdk.planner.listener.ComputeRouteListener
import com.benomad.msdk.planner.route.Route
import com.benomad.msdk.planner.route.RouteResult
import com.benomad.msdk.planner.route.options.RouteOptions
import com.benomad.sample.guidance.GpsController
import com.benomad.sample.guidance.GuidanceLifecycleService
import com.benomad.sample.guidance.GuidanceStyles
import com.benomad.sample.guidance.NavigationController
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Owns the **CircuitNav** lifecycle: build a circuit from a chosen definition file ([CircuitSource] —
 * a bundled `assets/circuits/` example or a document the user picked), then run a circuit guidance
 * session (the map's "Start circuit" button builds, then goes straight to guidance).
 *
 * Every `CircuitNavigation` call is kept in this one file. It reuses the shared pieces rather than
 * duplicating them: [GpsController] for the location source, [NavigationController] for listener
 * registration + the foreground-service notification, and [GuidanceStyles] for the maneuver icons.
 * [CircuitNavigation] delegates to the same [Navigation] engine the map's tracking uses (a circuit
 * session and a tracking session are mutually exclusive — starting one stops the other).
 *
 * Build + start pipeline:
 * 1. [build]: [GeoDecoder.mapMatchCircuitWaypoints] snaps the circuit waypoints to the road network.
 * 2. [build]: [Planner.computeRoute] turns the matched points into a drivable [Route].
 * 3. [start]: [CircuitNavigation.startSession] runs it with the parsed [CircuitOptions].
 *
 * While a circuit runs it also exposes [circuitState] (live percentage, engine state, the "join at"
 * / restart-candidate percentage, and the menu/restart-cursor flags) for the guidance overlay, fed
 * by a [CircuitNavigationListener] (leave/resume/can-join events) and a [NavigationProgressListener]
 * (the live percentage off [CircuitProgress]).
 */
class CircuitController(
    private val appContext: Context,
    private val repository: CircuitCommandRepository,
    private val planner: Planner,
    private val gpsController: GpsController,
    private val navigationController: NavigationController,
) {

    // Both fetched with the no-arg getInstance(): CircuitNavigation wraps the same Navigation
    // singleton, already initialized by NavigationController (a constructor dependency above).
    private val navigation: Navigation get() = Navigation.getInstance()
    private val circuit: CircuitNavigation get() = CircuitNavigation.getInstance()

    /** A built circuit: the route, its parsed command, and the per-matched-waypoint messages. */
    data class Prepared(val route: Route, val command: CircuitCommand, val messages: List<String?>)

    /** Outcome of [build]. */
    sealed interface BuildResult {
        data object Success : BuildResult
        data class Failure(val message: String) : BuildResult
    }

    /**
     * The circuit built+armed by [build], awaiting [start] (set by [build], consumed by [start], or
     * dropped by [clearPending]). The guidance screen reads this to decide whether to launch a
     * circuit instead of a normal route.
     */
    var pendingCircuit: Prepared? = null
        private set

    private val _circuitState = MutableStateFlow(CircuitGuidanceState())

    /** Live circuit UI state for the guidance overlay; reset to empty whenever no circuit runs. */
    val circuitState: StateFlow<CircuitGuidanceState> = _circuitState.asStateFlow()

    // The command of the RUNNING circuit, kept after start() consumes pendingCircuit: its reroute
    // mode drives the leave behaviour, its interval end bounds a restart, its timeout the menu.
    private var current: CircuitCommand? = null

    // Per-matched-waypoint messages for the running circuit, index-aligned with Route.waypoints (the
    // matched-and-kept order). Looked up by onViaPointReached's curWaypointIndex.
    private var currentMessages: List<String?> = emptyList()

    /** How long the free-drive menu stays up before auto-dismissing (ms). */
    val menuTimeoutMs: Long get() = current?.reroutePopupTimeoutMs ?: DEFAULT_MENU_TIMEOUT_MS

    // reroutePopupTimeoutMs == 0 means "skip the on-leave free-drive popup": the configured rerouteMode
    // (reroute back to the circuit, or switch to free drive) is applied automatically, without any menu.
    private val skipReroutePopup: Boolean get() = current?.reroutePopupTimeoutMs == 0L

    // Per-tap step of the restart cursor, recomputed from the circuit length on each restart.
    private var restartStepPercent: Double = 1.0

    // Set on the main thread the moment teardown begins, so a Stop tap and a task-removal swipe can't
    // both run stopSession (the second sees this and bails). Re-armed by start(). Main-thread only.
    private var tearingDown = false

    // Circuit events (delivered on the main thread by the SDK). In REROUTE mode, leaving the circuit
    // opens the menu so the driver can choose Free Drive or a new start position instead of the
    // automatic reroute; in FREE_DRIVE mode the engine switches itself and onCanJoinCircuit drives
    // the "Join at %" prompt on the pill.
    private val circuitListener = object : CircuitNavigationListener {
        override fun onCircuitLeft(percentage: Double, position: GeoPoint) {
            if (current == null) return // ignore any late callback after the session was torn down
            // REROUTE mode offers the free-drive menu — UNLESS reroutePopupTimeoutMs == 0, which means
            // "skip the popup and reroute automatically" (the engine already reroutes per rerouteMode).
            if (current?.rerouteMode == RerouteMode.REROUTE &&
                !skipReroutePopup &&
                !_circuitState.value.restartActive
            ) {
                _circuitState.update { it.copy(menuVisible = true) }
            }
        }

        override fun onCircuitResumed(percentage: Double, position: GeoPoint, missedGeometry: List<GeoPoint>) {
            if (current == null) return // ignore any late callback after teardown
            // joinAtPercent doubles as the restart candidate — don't clear it while the cursor is up.
            if (_circuitState.value.restartActive) return
            _circuitState.update { it.copy(joinAtPercent = null) }
        }

        override fun onCanJoinCircuit(toPercent: Double?) {
            if (current == null) return // ignore any late callback after teardown
            // Don't clobber the restart candidate while the restart cursor is up (both use joinAtPercent).
            if (_circuitState.value.restartActive) return
            // "Join at %" is a free-drive concept. In REROUTE mode the engine rejoins automatically, so
            // suppress the prompt while it is routing back (the SDK may fire this regardless of mode,
            // despite its KDoc).
            if (_circuitState.value.navState == CircuitNavigationState.ROUTING_TO_CIRCUIT) return
            _circuitState.update { it.copy(joinAtPercent = toPercent) }
        }
    }

    // The live percentage + engine state ride the shared progress stream as a CircuitProgress (a
    // GuidanceProgress, so the normal guidance bars keep working). A SEPARATE listener from
    // GuidanceViewModel's keeps all circuit logic in this package. joinAtPercent is left untouched
    // here — it is owned by the can-join / restart flows.
    private val circuitProgressListener = object : NavigationProgressListener {
        override fun onNavigationProgressChanged(navigationProgress: TrackingProgress) {
            val circuitProgress = navigationProgress as? CircuitProgress ?: return
            _circuitState.update {
                it.copy(
                    currentPercent = circuitProgress.circuitPercentage,
                    navState = circuitProgress.circuitNavigationState,
                )
            }
        }
    }

    // Per-waypoint messages. The base guidance engine fires onViaPointReached for each via-point
    // reached. curWaypointIndex is 1-based: 1 = the first via-point, which is also currentMessages[1]
    // (the departure sits at index 0 and is never reached as a via-point), so curWaypointIndex is used
    // directly as a 0-based index into currentMessages and always lands on the reached waypoint. The
    // closing point is the DESTINATION → it fires onDestinationReached, never here, so the first and
    // last waypoints' messages are not surfaced this way.
    private val circuitArrivalListener = object : ArrivalListener {
        override fun onDestinationReached() { /* arrival is handled by GuidanceViewModel's own listener */ }

        override fun onViaPointReached(iniWaypointIndex: Int, curWaypointIndex: Int, skipped: Boolean) {
            if (skipped) return // bypassed without actually reaching it → no message
            val message = currentMessages.getOrNull(curWaypointIndex) ?: return
            // Bump the id so the UI's auto-dismiss timer restarts even for two identical consecutive
            // messages (StateFlow would otherwise suppress an equal-value update).
            _circuitState.update { it.copy(waypointMessage = message, waypointMessageId = it.waypointMessageId + 1) }
        }
    }

    /**
     * Loads the chosen [source], map-matches the waypoints, and computes the circuit [Route]. On
     * success the result is armed in [pendingCircuit] (consumed by [start]).
     */
    suspend fun build(source: CircuitSource): BuildResult {
        val command = runCatching { repository.load(source) }
            .getOrElse { return BuildResult.Failure(it.message ?: "Could not read the circuit file.") }
        val matches = mapMatch(command)
            ?: return BuildResult.Failure("Could not map-match the circuit waypoints.")
        // Keep the matched points AND their messages in the same compacted order, dropping any that
        // failed to map-match — so each message stays aligned with its point (matches[i] ↔ input i).
        val matchedPoints = mutableListOf<GeoPoint>()
        val matchedMessages = mutableListOf<String?>()
        matches.forEachIndexed { index, match ->
            match.mapMatchedWaypoint?.let { point ->
                matchedPoints += point
                matchedMessages += command.messages.getOrNull(index)
            }
        }
        if (matchedPoints.size < 2) {
            return BuildResult.Failure("Not enough circuit waypoints could be matched to roads.")
        }
        val route = computeRoute(matchedPoints)
            ?: return BuildResult.Failure("No circuit route could be computed from the waypoints.")
        pendingCircuit = Prepared(route, command, matchedMessages)
        return BuildResult.Success
    }

    /** Discards an armed-but-unstarted circuit (e.g. the user left the preview without starting). */
    fun clearPending() {
        pendingCircuit = null
    }

    /**
     * Map-matches the circuit waypoints (off-road sections honoured by the SDK). Returns the raw
     * results in 1:1 input order (`mapMatchedWaypoint` is null for an unmatched waypoint), or null if
     * the call errored — [build] compacts them, keeping messages aligned.
     */
    private suspend fun mapMatch(command: CircuitCommand): List<MapMatchedPointResult>? =
        suspendCancellableCoroutine { continuation ->
            // GeoDecoder has no cancel API: if this coroutine is cancelled (e.g. the user leaves the
            // preview mid-build), the native call still runs to completion and releases GeoDecoder's
            // internal single-flight lock — but its late result is discarded by the isActive guard.
            // A rapid re-entry can hit a transient BUSY (surfaced as a build failure; Retry recovers).
            GeoDecoder.mapMatchCircuitWaypoints(
                // EMERGENCY ignores most road restrictions — appropriate for circuit map-matching,
                // since a circuit is a free-form loop rather than a regular A→B trip.
                transportationMode = TranspMode.EMERGENCY,
                waypoints = command.waypoints,
                startUTurnThreshold = command.startUTurnThreshold,
                callback = object : MapMatchedPointCallback {
                    override fun onResult(matches: List<MapMatchedPointResult>, matchCount: Int) {
                        // matches[i] corresponds to input waypoint i; mapMatchedWaypoint is null when unmatched.
                        if (continuation.isActive) continuation.resume(matches)
                    }

                    override fun onError(error: Error) {
                        // Log the code so a client can tell BUSY apart from a license issue
                        // (FUNCTION_NOT_ALLOWED) — the entry button is license-gated, so the latter
                        // should never reach here, but it's worth surfacing if it does.
                        Log.w(TAG, "mapMatchCircuitWaypoints failed (code=${error.code})")
                        if (continuation.isActive) continuation.resume(null)
                    }
                },
            )
        }

    /**
     * Builds a [RoutePlan] from the matched points (first = departure, last = destination, the rest
     * = via-points) and computes a single circuit route. Returns null on error / no route.
     */
    private suspend fun computeRoute(matched: List<GeoPoint>): Route? =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { planner.cancel() }
            val plan = RoutePlan(
                departures = listOf(matched.first()),
                destinations = listOf(matched.last()),
                viaPoints = matched.drop(1).dropLast(1),
                // A circuit is one fixed loop: no alternatives, default profile.
                routeOptions = RouteOptions(maxAlternativeRoutes = 0),
            )
            planner.computeRoute(
                plan,
                object : ComputeRouteListener {
                    override fun onComputeError(planner: Planner, error: Error) {
                        Log.w(TAG, "Circuit route computation failed (code=${error.code})")
                        if (continuation.isActive) continuation.resume(null)
                    }

                    override fun onComputeFinished(planner: Planner, results: List<RouteResult>) {
                        if (continuation.isActive) continuation.resume(results.firstOrNull()?.route)
                    }
                },
            )
        }

    /**
     * Starts the [pendingCircuit]: applies the circuit options, binds GPS + sets up the engine, then
     * runs [CircuitNavigation.startSession] with the parsed options. Returns false if there is nothing
     * armed or a step failed.
     *
     * The license is re-checked inside the SDK call, but the entry button is already gated on the
     * circuit option, so a started session here is always licensed. Runs on the real device GPS
     * (the circuit has no demo mode).
     */
    suspend fun start(): Boolean {
        val prepared = pendingCircuit ?: return false
        val command = prepared.command
        tearingDown = false // re-arm the teardown guard for this fresh session

        // Apply the circuit options FIRST, before the session starts. The engine reads the "hide
        // passed" settings (which are SharedPreferences written here) WHEN the session starts —
        // applying them afterwards only takes effect on the NEXT session, so the very first circuit
        // would show its already-driven part. Doing it up front (before the GPS/engine work below)
        // also leaves the async preference write ample time to settle before startSession. This
        // mirrors normal guidance, which sets hidePassedRoute before startSession. rerouteMode is a
        // plain field read later, when the driver leaves the circuit.
        withContext(Dispatchers.Main) {
            circuit.rerouteMode = command.rerouteMode
            circuit.setCircuitAutoResumeDistance(appContext, command.autoResumeDistanceM)
            // Hide the already-driven geometry: hidePassedRoute (route polyline) + hidePassedCircuit
            // (circuit overlay) — both are needed.
            navigation.hidePassedRoute(appContext, command.hidePassedCircuit)
            circuit.hidePassedCircuit(appContext, command.hidePassedCircuit)
            // Custom circuit-polyline style (the circuitPolylineStyle option): a class id (>= 10000) that must
            // be registered in the loaded map style. Only override when a valid id is provided — the SDK
            // already draws the circuit in its own built-in style (distinct from the active route), and
            // calling setCircuitClassID with an id the style doesn't define drops it back to the plain
            // route style. So the default 0 deliberately leaves the built-in circuit style in place.
            if (command.circuitPolylineStyle >= MIN_CIRCUIT_CLASS_ID) {
                circuit.setCircuitClassID(command.circuitPolylineStyle)
            }
        }

        val source = gpsController.deviceSource()
        // GPSManager.start registers a GNSS callback → main thread.
        val started = withContext(Dispatchers.Main) { gpsController.start(source) }
        if (!started) return false
        val bound = withContext(Dispatchers.IO) { gpsController.bind(navigation, source) }
        if (!bound) {
            // GPS was started above; release it so a failed bind doesn't leave the GNSS callback running.
            withContext(Dispatchers.Main) { gpsController.stop() }
            return false
        }

        withContext(Dispatchers.Main) {
            // Same engine setup as a normal session (the circuit runs on the Navigation engine).
            // The circuit-specific options were already applied at the top of this function.
            navigation.ttsMode = navigation.isTTSAvailable(appContext)
            navigation.audioEnabled = true
            navigation.zoomLevel3D = GUIDANCE_ZOOM
            navigation.setNavigationMapViewMode(NavigationMapViewMode.GUIDANCE_VIEW_3D)
        }

        // Register the circuit listeners (and the state they read) BEFORE startSession, so an early
        // callback can't be missed — mirroring the normal flow, which registers its listeners in the
        // ViewModel before starting. Rolled back below if the session fails to start, so a retry
        // re-registers cleanly instead of double-registering.
        current = command
        currentMessages = prepared.messages
        _circuitState.value = CircuitGuidanceState()
        withContext(Dispatchers.Main) {
            navigationController.addProgressListener(circuitProgressListener)
            navigationController.addArrivalListener(circuitArrivalListener)
            circuit.addCircuitNavigationListener(circuitListener)
        }

        val sessionStarted = withContext(Dispatchers.Default) {
            val error = circuit.startSession(
                appContext,
                navigationController.buildNotificationContent(),
                prepared.route,
                GuidanceStyles.instructionsIconsStyles(appContext),
                command.options,
            )
            // A code==0 Error means success too (the SDK's startSession success sentinel).
            error == null || error.code == 0L
        }
        if (sessionStarted) {
            pendingCircuit = null // consumed
            // Mark active, preserving any progress tick that arrived in the registration→start window.
            _circuitState.update { it.copy(active = true) }
            // Reuse the task-removal sentinel so swiping the app away stops the native session.
            appContext.startService(Intent(appContext, GuidanceLifecycleService::class.java))
        } else {
            // Roll back the registration + state so a later retry re-registers cleanly, and release the
            // GPS started above — the lifecycle service was never started on this failure path, so there
            // is no other teardown to stop it.
            withContext(Dispatchers.Main) {
                navigationController.removeProgressListener(circuitProgressListener)
                navigationController.removeArrivalListener(circuitArrivalListener)
                circuit.removeCircuitNavigationListener(circuitListener)
                gpsController.stop()
            }
            current = null
            currentMessages = emptyList()
            _circuitState.value = CircuitGuidanceState()
        }
        return sessionStarted
    }

    /**
     * Stops the circuit session. [CircuitNavigation.stopSession] clears the circuit state and
     * delegates to the engine; we then release GPS and stop the sentinel service. Call on the main
     * thread — it sets the main-thread-only [tearingDown] guard before its first suspension.
     */
    @MainThread
    suspend fun stop() {
        // Claim teardown before suspending below, so a concurrent task-removal (onTaskRemoved → stopNow)
        // can't also stop the session. Set on the main thread (stop() starts on Main), so stopNow() —
        // also on Main — observes it. Already torn down → nothing to do.
        if (tearingDown) return
        tearingDown = true
        // Unregister first so no late callback updates the state after teardown.
        withContext(Dispatchers.Main) {
            navigationController.removeProgressListener(circuitProgressListener)
            navigationController.removeArrivalListener(circuitArrivalListener)
            circuit.removeCircuitNavigationListener(circuitListener)
        }
        // Only stop the native session if one actually started — start() may have failed and rolled
        // back (active never set), leaving nothing to stop. Mirrors the guard in stopNow().
        withContext(Dispatchers.Default) { if (_circuitState.value.active) circuit.stopSession(appContext) }
        // stopSession does not release the GPS source (same as the normal path).
        withContext(Dispatchers.Main) { gpsController.stop() }
        appContext.stopService(Intent(appContext, GuidanceLifecycleService::class.java))
        resetState()
    }

    /**
     * Synchronous circuit teardown for the task-removal path ([GuidanceLifecycleService.onTaskRemoved]),
     * where we cannot suspend. Mirrors [NavigationController.stopGuidanceNow]: stop the native session,
     * then reset our state so the active flag doesn't stay stuck if the process survives task removal.
     * Does NOT release the GPS source — the caller ([GuidanceLifecycleService.onTaskRemoved]) does that
     * itself, unlike [stop] which releases it inline.
     */
    @MainThread
    fun stopNow() {
        // If an in-app stop() already claimed teardown, don't stop the session a second time.
        if (tearingDown) return
        tearingDown = true
        navigationController.removeProgressListener(circuitProgressListener)
        navigationController.removeArrivalListener(circuitArrivalListener)
        circuit.removeCircuitNavigationListener(circuitListener)
        if (_circuitState.value.active) circuit.stopSession(appContext)
        resetState()
    }

    // --- Circuit overlay actions (called from CircuitGuidanceOverlay) ---

    /** Rejoin the circuit from free drive (after [CircuitNavigationListener.onCanJoinCircuit]). */
    fun joinCircuit() {
        circuit.joinCircuit()
        _circuitState.update { it.copy(joinAtPercent = null) }
    }

    /** Switch to free drive — stops the automatic reroute back to the circuit. */
    fun enableFreeDrive() {
        val error = circuit.enableFreeDrive()
        if (error != null && error.code != 0L) {
            // Leave the menu open so the user can retry — don't pretend free drive engaged.
            Log.w(TAG, "enableFreeDrive failed (code=${error.code})")
            return
        }
        _circuitState.update { it.copy(menuVisible = false) }
    }

    /** Open the free-drive menu (Free Drive / New position). */
    fun openMenu() = _circuitState.update { it.copy(menuVisible = true) }

    /** Close the free-drive menu (explicit dismiss or the auto-dismiss timeout). */
    fun dismissMenu() = _circuitState.update { it.copy(menuVisible = false) }

    /**
     * Enter "restart from a new position" mode: seed the candidate at the current position and
     * compute the per-tap step from the circuit length (≈50 m per −/+ tap).
     */
    fun startRestart() {
        val length = circuit.circuitLength
        restartStepPercent = if (length > 0) RESTART_STEP_METERS * 100.0 / length else 1.0
        val candidate = _circuitState.value.currentPercent ?: 0.0
        _circuitState.update { it.copy(menuVisible = false, restartActive = true, joinAtPercent = candidate) }
    }

    /** Nudge the restart candidate along the circuit, clamped to [current position, circuit end]. */
    fun nudgeRestart(forward: Boolean) {
        if (!_circuitState.value.restartActive) return
        // Floor at the vehicle's current position (can't restart behind it); 0.0 is only a fallback
        // for the rare case where no progress tick has arrived yet.
        val floor = _circuitState.value.currentPercent ?: 0.0
        val end = current?.options?.interval?.end ?: 100.0
        val step = if (forward) restartStepPercent else -restartStepPercent
        val candidate = ((_circuitState.value.joinAtPercent ?: floor) + step).coerceIn(floor, end)
        _circuitState.update { it.copy(joinAtPercent = candidate) }
    }

    /**
     * Restart the circuit from the chosen candidate. blockFromPercent = 0 marks the circuit from 0% up
     * to the candidate as blocked, so the engine routes around the skipped section to reach it.
     */
    fun confirmRestart() {
        val percent = _circuitState.value.joinAtPercent ?: return
        val end = current?.options?.interval?.end ?: 100.0
        val error = circuit.restartCircuitFrom(
            CircuitOptions(interval = PercentageInterval(start = percent, end = end), blockFromPercent = 0.0),
        )
        if (error != null && error.code != 0L) {
            // Keep the restart cursor up so the user can adjust/retry — don't dismiss it as if it worked.
            Log.w(TAG, "restartCircuitFrom failed (code=${error.code})")
            return
        }
        _circuitState.update { it.copy(restartActive = false, joinAtPercent = null) }
    }

    /** Leave restart mode without changing the circuit. */
    fun cancelRestart() = _circuitState.update { it.copy(restartActive = false, joinAtPercent = null) }

    /** Map position of the current restart candidate, for the overlay's POI + camera. */
    fun restartCandidatePosition(): GeoPoint? =
        _circuitState.value.joinAtPercent?.let { circuit.getCircuitPositionFromPercent(it) }

    /** Clears the on-screen waypoint message (called after its display timeout). */
    fun clearWaypointMessage() = _circuitState.update { it.copy(waypointMessage = null) }

    private fun resetState() {
        current = null
        currentMessages = emptyList()
        pendingCircuit = null
        _circuitState.value = CircuitGuidanceState()
    }

    private companion object {
        const val TAG = "CircuitController"

        // The SDK's 3D follow-camera default is too close; 16.0 keeps the route + maneuver arrows
        // at a comfortable size.
        const val GUIDANCE_ZOOM = 16.0

        // Restart cursor: distance moved per − / + tap, converted to a % of the circuit length.
        const val RESTART_STEP_METERS = 50.0

        // Minimum valid custom circuit-polyline class id (the circuitPolylineStyle option); below this
        // (incl. the default 0) the SDK's built-in circuit style is kept instead of overriding it.
        const val MIN_CIRCUIT_CLASS_ID = 10_000L

        // Free-drive menu auto-dismiss fallback when the command omits reroutePopupTimeoutMs.
        const val DEFAULT_MENU_TIMEOUT_MS = 20_000L
    }
}

/**
 * Live UI state for a running circuit, exposed by [CircuitController.circuitState] and rendered by
 * the circuit guidance overlay. Every field is updated on the main thread (the SDK delivers circuit
 * progress and events there).
 */
data class CircuitGuidanceState(
    /** True while a circuit session is running (gates the overlay + message visibility). */
    val active: Boolean = false,
    /** Live position on the circuit (%), from [CircuitProgress]; can exceed 100 on extra laps. */
    val currentPercent: Double? = null,
    /** Engine circuit state: on the circuit, rerouting back to it, or free drive. */
    val navState: CircuitNavigationState? = null,
    /**
     * Dual-use percentage: the point the driver can JOIN at during free drive (from `onCanJoinCircuit`),
     * or — while [restartActive] — the candidate restart point.
     */
    val joinAtPercent: Double? = null,
    /** The free-drive menu (Free Drive / New position) is open. */
    val menuVisible: Boolean = false,
    /** The restart-from-position cursor (− / + / cancel) is active. */
    val restartActive: Boolean = false,
    /** The latest reached-waypoint message to display (null = none); auto-cleared after a timeout. */
    val waypointMessage: String? = null,
    /**
     * Bumped each time a [waypointMessage] is posted, so the UI's auto-dismiss timer restarts even when
     * two consecutive waypoints carry identical text (a [StateFlow] would otherwise suppress the equal update).
     */
    val waypointMessageId: Int = 0,
)
