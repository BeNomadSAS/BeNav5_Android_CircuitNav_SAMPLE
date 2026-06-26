package com.benomad.sample.circuit

import android.content.Context
import android.net.Uri
import android.util.Log
import com.benomad.msdk.core.geocoding.Waypoint
import com.benomad.msdk.core.geocoding.WaypointStatus
import com.benomad.msdk.navigation.circuit.CircuitOptions
import com.benomad.msdk.navigation.circuit.PercentageInterval
import com.benomad.msdk.navigation.circuit.RerouteMode
import com.benomad.sample.sdk.geoPoint
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import org.json.JSONObject

/**
 * A circuit "command" parsed from a chosen circuit-definition file (a bundled one under
 * `assets/circuits/` or a document the user picked — see [CircuitSource]): the ordered [waypoints]
 * (already built as mSDK [Waypoint]s, including any off-road sections) plus the options the
 * build/start pipeline needs.
 *
 * The sample reads these from JSON files; in a real integration the same data could just as well
 * arrive over your own command channel. Only the fields the SDK consumes are kept.
 */
data class CircuitCommand(
    val waypoints: List<Waypoint>,
    /**
     * Optional per-waypoint message, aligned 1:1 with [waypoints] (null when a waypoint has none).
     * Shown when that waypoint is reached during guidance — see [CircuitController]'s arrival listener.
     * A message on the FIRST (departure) or LAST (destination) waypoint is never surfaced: the display
     * is driven by the via-point arrival callback, which fires only for the intermediate waypoints.
     */
    val messages: List<String?>,
    /** Portion of the circuit to drive + optional blocked section. */
    val options: CircuitOptions,
    /** What the engine does when the driver leaves the circuit path (from the `freeDriveAuto` option). */
    val rerouteMode: RerouteMode,
    /** Below this distance (m) the engine auto-rejoins the circuit; above it, it asks first. */
    val autoResumeDistanceM: Int,
    /** Hide the already-driven part of the circuit on the map. */
    val hidePassedCircuit: Boolean,
    /**
     * Map-style class id for a custom circuit polyline style (the `circuitPolylineStyle` option, must
     * be >= 10000). The default 0 (or any id the loaded map style doesn't define) keeps the SDK's
     * built-in circuit style — see the `setCircuitClassID` guard in [CircuitController.start].
     */
    val circuitPolylineStyle: Long,
    /** U-turn detection threshold (m) at the circuit start, used during map-matching. */
    val startUTurnThreshold: Int,
    /**
     * How long the "left the circuit" free-drive menu stays up before auto-dismissing, in ms.
     * Parsed from the `reroutingPopupTimeout` option (seconds) × 1000; 0 = skip the popup entirely.
     */
    val reroutePopupTimeoutMs: Long,
)

/**
 * Where a circuit definition is read from: a bundled example under `assets/circuits/`, or a document
 * the user picked from device storage (via the system file picker). Each carries a [label] for the UI.
 */
sealed interface CircuitSource {
    val label: String

    /** A bundled example circuit, by file name under `assets/circuits/` (e.g. `circuit.json`). */
    data class Asset(val fileName: String) : CircuitSource {
        override val label: String get() = fileName.removeSuffix(".json")
    }

    /** A circuit document the user picked from device storage (a `content://` URI). */
    data class Document(val uri: Uri, override val label: String) : CircuitSource
}

/**
 * Loads and parses a circuit definition (a bundled file under `assets/circuits/`, or a document the
 * user picked — see [CircuitSource]) into mSDK objects. No database, no remote channel — just JSON a
 * client can bundle or supply at runtime.
 *
 * JSON shape — a single `waypoints` array plus an `options` block:
 * - `waypoints[]`: `lon`/`lat` (required), optional `heading` (degrees clockwise from North),
 *   `radius` (m), `avoidUTurn`/`useStartAngle`/`useStopRoadSide` (`YES`/`NO`/`UNDEF`),
 *   `ignoreTrafficDirection`/`ignoreRoadBlocks`/`ignoreRestrictions`/`ignorePoint` (booleans),
 *   `offRoadPolyline[]` (a list of `{lon,lat}` for an off-road section), and an optional `message`
 *   (shown when that waypoint is reached during guidance — not for the first/last waypoint).
 * - `options`: `startPercentage`/`stopPercentage`, `blockStartPercentage` (or null to disable),
 *   `freeDriveAuto` (`false` = reroute back to the circuit, `true` = switch to free drive),
 *   `freeDriveAutoResumeDistance` (m), `hidePassedCircuit`, `circuitPolylineStyle` (map-style class
 *   id >= 10000 to override the circuit style, or 0 to keep the SDK's built-in one), and
 *   `reroutingPopupTimeout` (SECONDS; 0 = skip the popup). Top-level `startUTurnThreshold` (m).
 */
class CircuitCommandRepository(private val appContext: Context) {

    /**
     * The bundled example circuits available under `assets/circuits/`, for the source picker. A client
     * adds examples by dropping `.json` files in that folder (they are bundled on the next build).
     */
    fun listBundled(): List<CircuitSource.Asset> =
        appContext.assets.list(CIRCUITS_DIR).orEmpty()
            .filter { it.endsWith(".json", ignoreCase = true) }
            .sorted()
            .map { CircuitSource.Asset(it) }

    /**
     * Reads + parses the chosen [source] fresh (one-shot, on the "Start circuit" tap). Throws on a
     * missing / oversized / malformed file — the caller surfaces it as a build failure.
     */
    fun load(source: CircuitSource): CircuitCommand {
        val json = openStream(source).use { readCapped(it) }
        val root = JSONObject(json)
        val options = root.optJSONObject("options") ?: JSONObject()

        // Parse waypoints + their messages together so the two stay aligned even if a malformed
        // entry is dropped.
        val parsed = parseWaypoints(root.getJSONArray("waypoints"))
        require(parsed.size >= 2) { "A circuit needs at least 2 waypoints (got ${parsed.size})." }

        val interval = PercentageInterval(
            start = options.optDouble("startPercentage", 0.0),
            end = options.optDouble("stopPercentage", 100.0),
        )
        val blockFrom = if (options.isNull("blockStartPercentage")) null else options.optDouble("blockStartPercentage")

        return CircuitCommand(
            waypoints = parsed.map { it.waypoint },
            messages = parsed.map { it.message },
            options = CircuitOptions(interval = interval, blockFromPercent = blockFrom),
            // freeDriveAuto: true → FREE_DRIVE (switch to free drive on leaving), false → REROUTE (route back).
            rerouteMode = if (options.optBoolean("freeDriveAuto", false)) RerouteMode.FREE_DRIVE else RerouteMode.REROUTE,
            autoResumeDistanceM = options.optInt("freeDriveAutoResumeDistance", 500),
            hidePassedCircuit = options.optBoolean("hidePassedCircuit", true),
            circuitPolylineStyle = options.optLong("circuitPolylineStyle", 0L),
            startUTurnThreshold = root.optInt("startUTurnThreshold", 3000),
            // reroutingPopupTimeout is in SECONDS in the JSON; convert to ms (× 1000). 0 = skip the popup.
            // optDouble (not optInt) so a fractional value isn't silently dropped to the default.
            reroutePopupTimeoutMs = (options.optDouble("reroutingPopupTimeout", 20.0) * 1000.0).toLong(),
        )
    }

    /** A parsed waypoint plus its optional message (kept together so they stay index-aligned). */
    private data class ParsedWaypoint(val waypoint: Waypoint, val message: String?)

    private fun parseWaypoints(array: org.json.JSONArray): List<ParsedWaypoint> =
        // Parse entries independently so one malformed waypoint doesn't discard the whole circuit.
        (0 until array.length()).mapNotNull { index ->
            runCatching { parseWaypoint(array.getJSONObject(index)) }
                .onFailure { Log.w(TAG, "Skipping malformed circuit waypoint at index $index", it) }
                .getOrNull()
        }

    private fun parseWaypoint(json: JSONObject): ParsedWaypoint {
        val offRoad = json.optJSONArray("offRoadPolyline")?.let { arr ->
            (0 until arr.length()).map { i ->
                val point = arr.getJSONObject(i)
                geoPoint(point.getDouble("lon"), point.getDouble("lat"))
            }
        }
        val waypoint = Waypoint(
            lon = json.getDouble("lon"),
            lat = json.getDouble("lat"),
            // heading is clockwise degrees from North; absent → NaN (no constraint).
            heading = if (json.has("heading")) json.getDouble("heading") else Double.NaN,
            radius = json.optInt("radius", 0),
            avoidUTurn = waypointStatus(json.optString("avoidUTurn")),
            useStartAngle = waypointStatus(json.optString("useStartAngle")),
            useStopRoadSide = waypointStatus(json.optString("useStopRoadSide")),
            ignoreTrafficDirection = json.optBoolean("ignoreTrafficDirection", false),
            ignoreRoadBlocks = json.optBoolean("ignoreRoadBlocks", false),
            ignoreRestrictions = json.optBoolean("ignoreRestrictions", false),
            ignorePoint = json.optBoolean("ignorePoint", false),
            offroadPolyline = offRoad,
        )
        // Optional message shown when this waypoint is reached (blank/absent → none).
        return ParsedWaypoint(waypoint, json.optString("message").ifBlank { null })
    }

    /** Maps the JSON tri-state string to [WaypointStatus] (default [WaypointStatus.UNDEF]). */
    private fun waypointStatus(value: String): WaypointStatus = when (value.uppercase()) {
        "YES", "TRUE" -> WaypointStatus.YES
        "NO", "FALSE" -> WaypointStatus.NO
        else -> WaypointStatus.UNDEF
    }

    /** Opens the chosen source: a bundled asset under `circuits/`, or the picked document's stream. */
    private fun openStream(source: CircuitSource): InputStream = when (source) {
        is CircuitSource.Asset -> appContext.assets.open("$CIRCUITS_DIR/${source.fileName}")
        is CircuitSource.Document ->
            appContext.contentResolver.openInputStream(source.uri)
                ?: throw IOException("Could not open the picked circuit file.")
    }

    /**
     * Reads the stream to a String, rejecting anything larger than [MAX_CIRCUIT_BYTES] — a sanity cap
     * on a user-picked document, bounded so a huge file can't be read fully into memory first.
     */
    private fun readCapped(stream: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            require(total <= MAX_CIRCUIT_BYTES) { "Circuit file is too large (max ${MAX_CIRCUIT_BYTES / 1024} KB)." }
            out.write(buffer, 0, read)
        }
        return out.toByteArray().decodeToString()
    }

    private companion object {
        const val CIRCUITS_DIR = "circuits"
        const val TAG = "CircuitCommandRepo"
        // Sanity cap on a circuit file's size (mostly relevant to a user-picked document).
        const val MAX_CIRCUIT_BYTES = 1024 * 1024 // 1 MB
    }
}
