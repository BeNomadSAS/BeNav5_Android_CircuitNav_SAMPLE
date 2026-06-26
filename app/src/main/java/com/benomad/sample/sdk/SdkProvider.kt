package com.benomad.sample.sdk

import android.content.Context
import com.benomad.msdk.planner.Planner
import com.benomad.sample.circuit.CircuitCommandRepository
import com.benomad.sample.circuit.CircuitController
import com.benomad.sample.guidance.GpsController
import com.benomad.sample.guidance.NavigationController
import com.benomad.sample.onboarding.OnboardingPreferences

/**
 * Manual dependency-injection root for the BeNomad SDK objects.
 *
 * Created once in [com.benomad.sample.SampleApp.onCreate] and held for the whole
 * process lifetime. It replaces a DI framework (Hilt/Dagger) with a single, explicit
 * container so a client reading the sample can see exactly what is shared and where.
 *
 * The SDK singletons (the route planner, navigation controller, GPS source and the
 * circuit controller) are exposed here as lazy properties — they must be created only
 * after `Core.init(...)` has completed, so screens obtain them on demand rather than at
 * construction time.
 *
 * @property appContext the application [Context] (never an Activity) — the correct
 *   context for long-lived SDK objects such as `Navigation`.
 */
class SdkProvider(internal val appContext: Context) {

    /** Persisted onboarding state (consent flag + the user-supplied license). */
    val onboardingPreferences: OnboardingPreferences by lazy { OnboardingPreferences(appContext) }

    /** Wraps the asynchronous `Core.init(...)` call (license + LBO) as a suspend function. */
    val sdkInitializer: SdkInitializer by lazy { SdkInitializer() }

    /** Observes map-data download/streaming progress (full vs hybrid is decided by Core). */
    val mapDataController: MapDataController by lazy { MapDataController() }

    /** Loads and caches the map style chart applied to the MapView. */
    val mapStyleProvider: MapStyleProvider by lazy { MapStyleProvider() }

    /** Device GPS source, bound to the navigation engine for tracking/guidance. */
    val gpsController: GpsController by lazy { GpsController(appContext) }

    /** Tracking wrapper around the Navigation singleton (the map follows the user; the circuit reuses it). */
    val navigationController: NavigationController by lazy { NavigationController(appContext, gpsController) }

    /**
     * Single route-computation engine, kept for the whole app session and used by the circuit build
     * ([CircuitController]). The Planner is single-flight (it rejects a concurrent `computeRoute` with
     * `BUSY`); any future background use must account for that constraint.
     */
    val planner: Planner by lazy { Planner() }

    /** Parses the chosen circuit definition (a bundled `assets/circuits/` file or a picked document). */
    val circuitCommandRepository: CircuitCommandRepository by lazy { CircuitCommandRepository(appContext) }

    /** Builds and runs the circuit session — the feature this sample demonstrates. */
    val circuitController: CircuitController by lazy {
        CircuitController(appContext, circuitCommandRepository, planner, gpsController, navigationController)
    }
}
