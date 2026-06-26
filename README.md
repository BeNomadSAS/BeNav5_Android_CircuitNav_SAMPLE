# BeNomad mSDK — CircuitNav Sample

A complete, heavily-documented Android app showing how to build **circuit guidance** — guiding a driver
around a **predefined closed loop or fixed multi-point course** — with the **BeNomad mobile SDK (mSDK)**.
It is meant to be read end to end and adapted: every SDK touch-point is in the open, the non-obvious SDK
behaviours are documented at the call site, and the UI is built to be re-themed and re-laid-out without
forking any component.

Built from scratch as a single Gradle module, with **manual dependency injection** (no Hilt) and
**Jetpack Compose + Material 3**. The only third-party dependency is the mSDK itself. The home screen is a
map that follows the user; a **circuit source picker** on it launches the circuit (there is no
point-to-point navigation in this sample).

This README has two parts:

- **[Part 1 — Functional](#part-1--functional):** what circuit guidance is, how to run and configure the
  sample (the circuit file, the license).
- **[Part 2 — Technical](#part-2--technical):** how it is implemented — architecture, the exact mSDK call
  sequences, the per-waypoint message feature, the UI customisation, the **circuit traps** the sample
  works around, and the foundational **SDK gotchas** that apply to it.

---

## Contents

- [Getting started](#getting-started)
- [Part 1 — Functional](#part-1--functional)
  - [What CircuitNav is](#what-circuitnav-is)
  - [Activation & license](#activation--license)
  - [Using the sample](#using-the-sample)
  - [The circuit definition](#the-circuit-definition)
  - [How much the UI can be customised](#how-much-the-ui-can-be-customised)
- [Part 2 — Technical](#part-2--technical)
  - [Architecture](#architecture)
  - [The circuit package](#the-circuit-package)
  - [Build + start pipeline](#build--start-pipeline)
  - [Runtime listeners & per-waypoint messages](#runtime-listeners--per-waypoint-messages)
  - [Traps to avoid (CircuitNav)](#traps-to-avoid-circuitnav)
  - [Foundational SDK gotchas](#foundational-sdk-gotchas)
  - [Customising the UI (technical)](#customising-the-ui-technical)

---

## Getting started

### Prerequisites

- Android Studio (Ladybug or newer) and JDK 17.
- A BeNomad **license** (a *purchase UUID*) that **includes the `OPT.NAV.CIRCUIT` option** (see
  [Activation & license](#activation--license)).
- **Nexus** Maven credentials for the BeNomad artifact repository.
- A device/emulator with a **TTS engine** installed (for voice guidance).

### Credentials — `local.properties`

Copy `local.properties.sample` to `local.properties` (git-ignored) and fill in:

| Key | Purpose |
|---|---|
| `NEXUS_URL` | BeNomad Nexus Maven URL (where the `com.benomad.sdk:*` artifacts resolve from). |
| `NEXUS_USERNAME`, `NEXUS_PASSWORD` | Nexus credentials. |
| `MSDK_PURCHASE_UUID` *(optional)* | A developer default that pre-fills the in-app license screen so you never retype it. Not required to build. |

### Map resources (included)

The map resources ship with this repo at `app/src/main/assets/benomad_resources/` (the day map style
`day.cht`/`day.xml`, `Fonts/`, the POI/maneuver icons in `img/`, and `vehicle.png`) — there is nothing
to download or place yourself. `Core.init` deploys them into the app's external files directory on first
launch (it only re-deploys on a fresh install or a `versionCode` bump; see [Troubleshooting](#troubleshooting)).

### Build & run

The SDK is **not** initialized at app startup — initialization happens on the splash screen once you
have entered a license and granted location permission.

### Build configuration

| | |
|---|---|
| AGP | 8.13 |
| Gradle | 8.13 |
| Kotlin | 2.2.20 (Compose compiler plugin bundled with Kotlin 2.x) |
| Java / JVM target | 17 *(required by the mSDK)* |
| compileSdk / targetSdk | 35 |
| minSdk | 23 |
| Core-library desugaring | 2.1.5 — **mandatory** (`isCoreLibraryDesugaringEnabled = true`) |

The mSDK version is set **once** in `gradle/libs.versions.toml` (the `msdk` key). The coordinate depends
on the publish channel your Nexus hosts; set it to whatever is available to you. The app declares
**every** mSDK module it references, because the SDK's inter-module dependencies are `implementation`
(not transitive):

```
com.benomad.sdk:error-manager     // mandatory base
com.benomad.sdk:core              // init, license, map data, GeoPoint, DynamicLayersGroup
com.benomad.sdk:maps              // MapView, MapStyleLoader, POIStyle
com.benomad.sdk:geocoder          // GeoDecoder.mapMatchCircuitWaypoints (snaps waypoints to roads)
com.benomad.sdk:gps-manager       // GPSManager, LocationFromBuiltInGPS
com.benomad.sdk:vehicle-manager   // Vehicle/Profile types referenced by the planner's RouteOptions
com.benomad.sdk:planner           // Planner, RoutePlan, Route (the circuit route)
com.benomad.sdk:navigation        // Navigation + CircuitNavigation, listeners, foreground service
```

### Troubleshooting

- **`loadStyle failed` / `LoadFontMapping failed` during init.** `Core.init` deploys
  `assets/benomad_resources/` into the app's external files directory **only on first install or when
  `versionCode` increases**. If you change those assets after launching once, they are not re-deployed.
  Fix: clear app data (`adb shell pm clear com.benomad.sample`) or bump `versionCode`, then relaunch.
- **No *Start circuit* button.** Your license lacks the `OPT.NAV.CIRCUIT` option — see
  [Activation & license](#activation--license).
- **`UnsatisfiedLinkError` on the first SDK call.** Verify the mSDK AARs include your device's ABI.
- **No voice guidance.** The device needs an installed TTS engine; the sample only enables voice when
  `Navigation.isTTSAvailable()` is true.

---

## Part 1 — Functional

### What CircuitNav is

**CircuitNav** guides the driver around a **predefined circuit** — a closed loop or a fixed multi-point
course — instead of a point-to-point route. On top of normal turn-by-turn guidance it adds:

- **Position tracking as a percentage** (0–100%) along the circuit, which can exceed 100% on extra laps;
- **handling the driver leaving the circuit** — automatically reroute back to it, or switch to **free
  drive** (no rerouting, rejoin manually);
- a **"restart from a new position"** action — pick a point further along the circuit and resume there,
  treating the skipped section as blocked (used to drive around a blocked road);
- optional **per-waypoint messages** shown as the driver reaches each point.

In production the circuit definition usually arrives over a remote command channel; this sample loads it
from **editable bundled files** (`assets/circuits/`) — or a circuit JSON you pick on the device — so you
can try it without any backend.

### Activation & license

The feature requires a license that includes the **`OPT.NAV.CIRCUIT`** option. The entry point — a
**Start circuit** button — *hides itself* unless **both** the license carries that option **and** the
in-code flag `SdkConfig.CIRCUIT_NAV_ENABLED` is `true` (it is by default). Gating the single entry point
this way disables the feature cleanly when the license doesn't allow it, so no downstream call fails with
`FUNCTION_NOT_ALLOWED`. **If you don't see the button, your license lacks the option.**

### Using the sample

1. Launch the app, enter your license, grant location permission (one-time onboarding), and reach the map.
2. In the **Circuit** picker, choose a source — a **bundled example** (from `assets/circuits/`) or
   **Load from device…** to pick a circuit JSON from storage (the system file picker; no storage
   permission needed) — then tap **Start circuit**. Its waypoints are matched to roads and a route is
   computed (a brief spinner), then guidance starts on **real GPS** — vehicle symbol, maneuver bar, ETA,
   speed-limit and voice. A build failure shows a toast.
   - A circuit is fixed geography you may not be standing on. The SDK does **not** route you *to* the
     circuit; it starts the loop at the circuit's first waypoint and assumes you are at/near it. The
     3D-follow camera tracks your real position — **drag to pan** the map to the circuit (panning drops
     follow; the re-center button re-engages it).
3. A circuit overlay sits at the bottom-left, just above the route-info (ETA) bar:
   - a **progress pill** showing your position on the circuit as a percentage;
   - when you leave the circuit (in reroute mode), a **free-drive menu** — *Free drive* or *New position*
     (skipped if `reroutingPopupTimeout` is `0`; the pill still opens it on tap);
   - a **restart-from-position cursor** (`−` / `+` move a marker along the circuit, ✓ restarts from there,
     ✗ cancels);
   - in free drive, the pill becomes a tappable **"Join at X%"** to rejoin the circuit.
4. If a reached waypoint carries a **`message`**, it appears briefly in a card below the maneuver card
   (portrait) / to its right at the top (landscape).

### The circuit definition

Circuits are JSON files. **Bundled examples** live in `app/src/main/assets/circuits/` — add or edit
`.json` files there and rebuild, and they appear in the **Circuit** picker on the map. A user can also
**Load from device…** to pick a circuit JSON from storage at runtime (no rebuild, no storage permission).
Each file holds the ordered `waypoints` plus an `options` block and a top-level `startUTurnThreshold`:

| Field | Meaning |
|---|---|
| `waypoints[]` | The ordered points defining the circuit (**≥ 2** must match a road). See the waypoint fields below. |
| `startUTurnThreshold` | Metres; U-turn detection distance at the circuit start, used during map-matching (default `3000`). |
| `options.startPercentage` / `options.stopPercentage` | The portion of the circuit to actually drive, `0`–`100` (full circuit `0`→`100`; a partial circuit e.g. `30`→`80`). |
| `options.blockStartPercentage` | The section `[blockStartPercentage, startPercentage]` is treated as blocked; a value `>= startPercentage` (e.g. the default `100`) disables it. Use `null` for none. |
| `options.freeDriveAuto` | `false` — auto-reroute back to the circuit when the driver leaves it — or `true` — switch to free drive automatically. (Maps to the SDK's `RerouteMode`.) |
| `options.freeDriveAutoResumeDistance` | Metres; in free drive, rejoin the circuit automatically within this distance, otherwise prompt to *Join at %* (default `500`). |
| `options.hidePassedCircuit` | `true` to erase the already-driven part of the circuit from the map. |
| `options.circuitPolylineStyle` | Map-style **class id (`>= 10000`)** for a custom circuit-polyline style, applied via `setCircuitClassID`. The default `0` keeps the SDK's **built-in circuit style** (already distinct from the route); a class id your loaded map style **defines** overrides it. ⚠️ An id the style doesn't define drops the circuit onto the plain route style — leave it at `0` unless you've registered one. |
| `options.reroutingPopupTimeout` | **Seconds** the on-leave free-drive menu stays up before auto-dismissing. **`0` skips the popup entirely** — the configured behaviour (`freeDriveAuto`) is applied automatically. |

Each waypoint:

| Waypoint field | Meaning |
|---|---|
| `lon`, `lat` | **Required.** Longitude **then** latitude. |
| `heading` | Optional; desired heading in degrees clockwise from North. Omit for no constraint. |
| `radius` | Optional; match radius in metres. |
| `avoidUTurn`, `useStartAngle`, `useStopRoadSide` | Optional tri-state — `YES` / `NO` / `UNDEF`. |
| `ignoreTrafficDirection`, `ignoreRoadBlocks`, `ignoreRestrictions`, `ignorePoint` | Optional booleans relaxing routing constraints at that point. |
| `offRoadPolyline` | Optional `[ { "lon": …, "lat": … }, … ]` describing an off-road section leading to the waypoint. |
| `message` | Optional string shown briefly when this waypoint is reached during guidance. Only **intermediate** waypoints fire it — the first (departure) and last (destination) don't. |

A malformed waypoint is skipped (not fatal); the circuit needs at least two matched waypoints to build.
The `_comment` key in the bundled file is ignored by the parser.

### How much the UI can be customised

The sample is designed so a client can restyle it without forking any screen, through **two mechanisms**
(the technical how-to is in [Customising the UI (technical)](#customising-the-ui-technical)):

- **Theme (visuals).** Colours, type and the shared card style live in `ui/theme/`. Because the screens
  are built almost entirely from standard Material 3 components reading `MaterialTheme.colorScheme` /
  `typography`, **editing the theme files restyles the large majority of the UI** with no per-screen
  wiring. Light and dark themes are included and follow the system.
- **Layout (`modifier`).** Every screen and reusable component exposes a `modifier: Modifier = Modifier`
  applied to its root, so you can re-position, re-size, pad or wrap any of them from the call site
  without touching its internals.

A few elements are **intentionally not themed** because their meaning is fixed — the regulatory
speed-limit sign (white disc / red ring / black number) and the circular control buttons. Leave those
as-is when you re-brand.

---

## Part 2 — Technical

### Architecture

- **Single `:app` Gradle module**, organized by feature package under `com.benomad.sample` so every SDK
  touch-point is visible. The circuit feature lives almost entirely in `com.benomad.sample.circuit`.
- **Manual DI.** A single `SdkProvider` (built once in `SampleApp.onCreate`, reachable via
  `(application as SampleApp).sdk`) owns the process-lifetime SDK objects that must outlive screens:
  `NavigationController`, `GpsController`, `MapStyleProvider`, `MapDataController`, the circuit repository
  + controller, and the onboarding preferences. These are `lazy` because they may only be constructed
  **after** `Core.init` completes. ViewModels obtain the provider through a tiny `sdkViewModel(sdk) { … }`
  factory helper.
- **MVVM + StateFlow.** One ViewModel per screen exposing a single immutable UI-state via `StateFlow`
  (collected with `collectAsStateWithLifecycle`). Composables only render state and forward intent.
- **Controllers vs ViewModels — the key split.** SDK listener registration and **deterministic teardown**
  live in long-lived *controllers* held by `SdkProvider` (`NavigationController`, `CircuitController`),
  not in ViewModels. ViewModels create the listener objects and ask the controller to register/unregister
  them. This is what lets the SDK engine survive configuration changes while teardown stays explicit.
- **Async bridging.** Callback APIs (`Core.init`, `GeoDecoder.mapMatchCircuitWaypoints`,
  `Planner.computeRoute`) are wrapped into `suspend` functions via `suspendCancellableCoroutine`, run off
  the main thread, with results posted back to Main.

### The circuit package

Everything circuit-specific lives in `com.benomad.sample.circuit`; every `CircuitNavigation` call is in
one file (`CircuitController`).

- `CircuitCommandRepository.kt` — defines `CircuitSource` (a bundled `assets/circuits/` file or a picked
  document), lists the bundled examples, and parses the chosen one into mSDK objects (`Waypoint`s +
  `CircuitOptions` + reroute mode / auto-resume / hide-passed / polyline style + per-waypoint messages).
- `CircuitController.kt` — owns the whole circuit lifecycle: **build** (map-match → compute), **start** /
  **stop**, and the live circuit UI state (`StateFlow<CircuitGuidanceState>`) driven by the SDK listeners.
- `CircuitLauncher.kt` — the license-gated source picker (bundled examples + a system file picker for a
  device file) plus the *Start circuit* button; builds the chosen source (spinner) and hands off to
  guidance, or toasts on failure.
- `CircuitGuidanceOverlay.kt` — the progress pill / free-drive menu / restart cursor.
- `CircuitMessageCard.kt` — the per-waypoint message card (positioned by the guidance screen).

**One engine.** `CircuitNavigation.getInstance()` delegates to the same `Navigation` singleton, so the
circuit reuses the existing GPS binding, map attach/follow, foreground service and teardown. A circuit
session and the map's tracking session are mutually exclusive (starting one stops the other). Because
`CircuitProgress` extends `GuidanceProgress`, the standard maneuver / ETA / speed-limit bars keep working
unchanged during a circuit.

### Build + start pipeline

Steps 1–2 run in `CircuitController.build`, step 3 in `CircuitController.start`:

1. `build`: `GeoDecoder.mapMatchCircuitWaypoints(transportationMode = EMERGENCY, waypoints, callback,
   startUTurnThreshold)` snaps the circuit waypoints to the road network (EMERGENCY ignores most
   restrictions — appropriate for a free-form circuit). Off-road sections in a waypoint are honoured here.
2. `build`: `Planner.computeRoute(RoutePlan(departure, destination, viaPoints, RouteOptions(maxAlternativeRoutes
   = 0)))` turns the matched points into a single drivable `Route` (first = departure, last = destination,
   the rest = via-points).
3. `start`: `CircuitNavigation.startSession(appContext, notification, route, iconStyles, circuitOptions)`
   runs it, after applying the circuit options (see [the option-timing trap](#traps-to-avoid-circuitnav)).

### Runtime listeners & per-waypoint messages

`CircuitController` registers three listeners while a circuit runs (all removed on stop and on
task-removal):

- a `NavigationProgressListener` — reads `CircuitProgress.circuitPercentage` / `circuitNavigationState`
  for the pill;
- a `CircuitNavigationListener` — `onCircuitLeft` (open the menu in reroute mode unless
  `reroutingPopupTimeout == 0`), `onCircuitResumed`, `onCanJoinCircuit` (the *Join at %* prompt →
  `joinCircuit()`);
- an `ArrivalListener` — for per-waypoint messages.

The restart cursor maps a percentage to a position with `getCircuitPositionFromPercent`, marks it on the
map, and restarts via `restartCircuitFrom(CircuitOptions(...))`.

**Per-waypoint messages.** `ArrivalListener.onViaPointReached(iniWaypointIndex, curWaypointIndex, skipped)`
fires as each via-point is reached. `curWaypointIndex` is **1-based into `Route.waypoints` (departure = 0)**,
and the circuit's `Route.waypoints` is exactly our matched-waypoint list in order, so it indexes the
message array directly. The destination fires `onDestinationReached` (not this), so the first/last
waypoints don't surface a message. Map-matching drops unmatched waypoints, so the messages are carried
through it in the **same compacted order** as the points to stay aligned. `GuidanceScreen` renders the
message in a `CircuitMessageCard` (below the maneuver card in portrait, to its right in landscape) and
auto-dismisses it after a few seconds.

### Traps to avoid (CircuitNav)

These are the circuit-specific behaviours that cost the most time to get right — most are not obvious from
the API. The foundational gotchas in [Foundational SDK gotchas](#foundational-sdk-gotchas) — an `Error`
with `code == 0` meaning success, the foreground service not stopping the session on app-swipe, running
session calls off the main thread, the single-`MapView` attach rule, and not detaching the map in a
Compose `onDispose` — **all apply to circuits too**.

| Trap | How the sample handles it |
|---|---|
| **The engine does NOT route you *to* the circuit.** `startSession` begins the loop at the first waypoint and assumes the vehicle is already on/near it — there is no automatic "drive to the start" leg. | Start the circuit when you are on/near it; if you need a join leg, route to the first waypoint yourself first. `circuit/CircuitController.kt` |
| **A "New position" restart only visibly reroutes a vehicle that is on the circuit.** `restartCircuitFrom` blocks `[0, newPos]` and reroutes *around* it, computed from the live map-matched position. Off-circuit or stationary, the options are set but nothing is drawn (no on-circuit position to route from). | Verify it with a vehicle moving on/near the circuit. `circuit/CircuitController.confirmRestart` |
| **A simulated source (`LocationFromRoute`) cannot follow a reroute** — it replays the *original* circuit geometry, so a New-position restart computes a new route but the simulated vehicle stays on the old loop. | Check reroute / blocked-road behaviour on a real device on the circuit. |
| **The free-drive "superposition" is expected, not a bug.** Leaving in reroute mode makes the engine draw a connector route *back to* the circuit on top of the circuit overlay; `enableFreeDrive()` stops the rerouting but does NOT erase that already-drawn leg, so both linger. | Nothing to fix — SDK behaviour. A registered `circuitPolylineStyle` gives the circuit its own colour so the two read as distinct. `circuit/CircuitController.enableFreeDrive` |
| **Circuit options are read by the native layer *at* `startSession`.** `hidePassedCircuit` / `setCircuitAutoResumeDistance` / `Navigation.hidePassedRoute` persist a `SharedPreferences` value read when the session starts — applied *afterwards* they only take effect on the *next* session (so the first circuit shows its driven-over part). | Apply every option **before** `startSession`, and set **both** `hidePassedRoute` (route polyline) and `hidePassedCircuit` (circuit overlay). `circuit/CircuitController.start` |
| **`setCircuitClassID` with an id your map style doesn't define drops the circuit onto the plain route style** — worse than not calling it, since the built-in circuit style is already distinct. | Guarded to ids `>= 10000`; `circuitPolylineStyle` defaults to `0` (no call → built-in style). Only set a non-zero id your style registers. `circuit/CircuitController.start` |
| **`reroutingPopupTimeout` is in SECONDS**, and `0` means *skip the popup* (not "no timeout"). The menu-timeout API works in ms. | Parse seconds, convert `× 1000`; treat `0` as skip-the-menu. `circuit/CircuitCommandRepository.kt` |
| **`onViaPointReached.curWaypointIndex` is 1-based and never fires for the first (departure) or last (destination) waypoint** (the destination fires `onDestinationReached`), and map-matching **drops** unmatched waypoints. | Keep per-waypoint data (messages) aligned to the **compacted matched list** and index it by `curWaypointIndex`; don't expect a message on the first/last waypoint to show. `circuit/CircuitController.kt` |
| **A `MutableStateFlow` swallows an equal value** — two consecutive waypoints with identical message text won't re-fire a UI effect keyed on the text. | Carry a monotonic `waypointMessageId` and key the auto-dismiss effect on it. `circuit/CircuitController.kt`, `guidance/GuidanceScreen.kt` |
| **A Stop tap and an app-swipe can both tear the session down.** The in-app stop suspends to call `stopSession` off-main, freeing the main thread for the task-removal callback → a double `stopSession`. | A `tearingDown` flag, set on the main thread *before* suspending and re-armed on start, makes teardown run once. `circuit/CircuitController.kt` |
| **A failed `startSession` leaks the GPS source.** GPS is started + bound before `startSession`; on failure nothing else releases it. | Release GPS in the start-failure rollback (and on a failed bind); `GpsController.stop()` is idempotent. `circuit/CircuitController.start` |
| **Swallowing a `CircuitNavigation` error desyncs the UI from the engine.** `restartCircuitFrom` / `enableFreeDrive` return an `Error`; clearing the cursor/menu regardless makes the user think it worked while the engine disagrees. | Clear the UI only on success (`error == null || code == 0`); keep the cursor/menu up on failure. `circuit/CircuitController.kt` |

### Foundational SDK gotchas

These are general mSDK behaviours the circuit relies on — easy to get wrong, and each is also explained in
code at the file shown.

| Behaviour | How the sample handles it |
|---|---|
| **A non-null `Error` with `code == 0` can mean success.** The KDoc documents only "an `Error` or `null`", yet `initLocationDataSource` / `changeLocationDataSource` / `detachMapView` can return a non-null `Error` of `code 0` on success. | Treat success as `error == null || error.code == 0L`. `guidance/GpsController.kt`, `NavigationController.kt`, `circuit/CircuitController.kt` |
| **The Planner is single-flight; a fast re-compute hits a transient `BUSY`** (the error enum is excluded from the generated docs). | Cancel the prior computation and retry on `BUSY`. `circuit/CircuitController.kt` |
| **GPS `start()` must run on a thread with a Looper.** `LocationFromBuiltInGPS.start()` registers a GNSS callback bound to the caller's Looper. | Call `GPSManager.start()` / `stop()` on the main thread. `guidance/GpsController.kt` |
| **Rotating during a session can crash natively** (a race between the guidance thread and the GL view's destruction). | A broad `android:configChanges` keeps the Activity + MapView alive across rotation; re-apply the vehicle on-screen position on resize. `AndroidManifest.xml`, `guidance/NavigationController.kt` |
| **The SDK foreground/location service does not stop the *session* on app-swipe** — its `onTaskRemoved` only drops its own notification; the native session, progress thread and TTS keep running headless. | A small sentinel service (`android:stopWithTask="false"`) stops the session + GPS source in `onTaskRemoved`. `guidance/GuidanceLifecycleService.kt` |
| **`GeoPoint(lon, lat)` is longitude-first** (documented, but the inverse of the common `(lat, lng)` convention; no range validation). | Build every point through `geoPoint(longitude, latitude)`. `sdk/GeoExt.kt`, `circuit/CircuitCommandRepository.kt` |
| **Navigation attaches only one `MapView` at a time**, and a destroyed view auto-detaches via `onMapDestroyed`. **Do not `detachMapView` in a Compose `onDispose`** — it fires on rotation and during the screen-exit transition, where it would race the next screen's attach and unbind it. | The map screens never detach on dispose; sessions are stopped only on explicit Stop / back. `map/MapScreen.kt`, `guidance/GuidanceScreen.kt` |
| **Heavy session calls (`startSession`/`stopSession`) carry no threading contract** but do native + foreground-service work. | Dispatched off the main thread (our choice, to avoid blocking the UI). `circuit/CircuitController.kt`, `guidance/NavigationController.kt` |
| **`DynamicLayersGroup` form ownership** — a `Form` belongs to one class id at a time; `remove(classID)` destroys every form in that class. | The restart marker lives in a dedicated `DestinationMarkerManager` so it never touches other markers. `map/DestinationMarkerManager.kt` |

> **One deliberate display choice.** The maneuver distance is shown in coarse steps so it doesn't flicker
> every metre; for whole kilometres the value is **rounded up on purpose** (`(km + 0.5).roundToInt()`) so
> the figure is never lower than the real remaining distance — intentional, not a rounding bug.
> `sdk/GeoExt.kt`

### Customising the UI (technical)

**Theme** — `app/src/main/java/com/benomad/sample/ui/theme/`
- `Color.kt` — raw brand colour constants. **Change your brand colours here.**
- `Theme.kt` — maps the palette into `lightColorScheme`/`darkColorScheme`. **Change which colour fills
  which role here** (`primary` = primary buttons + the restart-confirm; `surface` = the overlay cards;
  `outline` = card borders). Plug `dynamicLightColorScheme/dynamicDarkColorScheme` in here for Android-12+.
- `Type.kt` — copies the Material 3 default scale and overrides only the weight to `Light`. **Change the
  font / weights / sizes here.**
- `Style.kt` — the shared overlay-card tokens `SampleCardShape` (10 dp corners) and `SampleCardElevation`
  (8 dp shadow), used by the guidance bars + circuit overlay. **Change the cards' silhouette/shadow here,
  once, for all of them.**

**Per-component layout & params**
- Every screen and component takes `modifier: Modifier = Modifier` applied to its root — pass a `Modifier`
  at the call site to re-position/re-size without forking. The guidance screen's portrait vs landscape
  layouts are produced purely by passing different modifiers to the *same* components.
- `ui/components/CircularIconButton.kt` (the shared control button) exposes `tint`, `shape` and
  `elevation` parameters — re-skin all control buttons by editing the component, or one instance by
  passing params.
- The guidance bars (`NextInstructionBar`, `RouteInfoBar`) and the circuit overlay take `shape` /
  `shadowElevation` so one composable renders either a flat bar or a rounded floating card.

**Intentionally not themed (semantic literals).** The speed-limit sign and the circular control buttons
(`CircleShape`) are hard-coded on purpose — their look carries meaning, not brand. Leave them when
re-theming. `MaterialTheme.shapes` is deliberately not overridden (the card radius lives in `Style.kt`
instead, so overriding it wouldn't move every Material `Card`/bottom-sheet corner).
